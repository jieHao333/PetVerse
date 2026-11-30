"""中文分词与进程内 BM25 索引：为知识库片段建内存倒排索引做关键词召回，按需惰性构建，并以 `kb_meta.version` 判断过期。

索引放在进程内的原因：千级片段全量构建只需毫秒级，改数据库全文检索则要新增表与迁移，收益不明显。
"""

import logging
import math
import re
import threading
from typing import Dict, List, Sequence, Tuple

logger = logging.getLogger(__name__)

# BM25 标准参数：K1 控制词频饱和速度，B 控制文档长度归一化强度，取值沿用经典默认。
_K1 = 1.5
_B = 0.75

# 查询词命中比例下限：长问句不该要求全部命中，取 20% 向上取整且至少命中 1 个词。
_MIN_QUERY_TERM_HIT_RATIO = 0.2

# 停用词表：中文虚词与常见疑问词几乎出现在任何问句里，保留只会稀释区分度。
_STOPWORDS = {
    "的", "了", "是", "在", "和", "也", "就", "都", "要", "还", "会", "可以", "什么", "怎么",
    "如何", "为什么", "为啥", "哪", "哪些", "多久", "几次", "多少", "是不是", "能不能",
    "有无", "以及", "或者", "但", "但是", "因为", "所以", "如果", "这", "那", "这个", "那个",
    "我们", "你们", "他们", "它", "他", "她", "自己", "一个", "一下", "有点", "挺", "很",
    "啊", "呀", "吧", "呢", "吗", "哦", "嗯", "，", "。", "？", "！", "、", "；", "：",
}
_PUNCT = re.compile(r"[\W_]+")

# 索引是进程级共享对象，重建时用锁串行化，避免并发请求各建一份。
_lock = threading.Lock()
_index: "LexIndex | None" = None
_index_version = -1


class LexIndex:
    """片段级 BM25 倒排索引，`postings[term][chunk_id] = 词频`，配合 `doc_len` 与平均长度算分。"""

    def __init__(self, rows: Sequence[Tuple[int, str]]) -> None:
        """构建索引，`rows` 为 `(chunk_id, tokens)` 序列，`tokens` 是空格分隔的词串"""
        self.postings: Dict[str, Dict[int, int]] = {}
        self.doc_len: Dict[int, int] = {}
        self.ids: List[int] = []
        for chunk_id, tokens in rows:
            terms = [t for t in tokens.split() if t]
            self.ids.append(chunk_id)
            # 长度为 0 时记为 1：后面要做除法，不能出现 0 长度导致除零或分数爆炸。
            self.doc_len[chunk_id] = len(terms) or 1
            counter: Dict[str, int] = {}
            for term in terms:
                counter[term] = counter.get(term, 0) + 1
            for term, freq in counter.items():
                self.postings.setdefault(term, {})[chunk_id] = freq
        self.total = len(self.ids)
        self.avg_len = (sum(self.doc_len.values()) / self.total) if self.total else 1.0

    def search(self, terms: Sequence[str], limit: int) -> List[Tuple[int, float, int]]:
        """按 BM25 打分检索，返回按分数降序的 `(chunk_id, 分数, 命中词数)` 列表。

        命中词数供上层做双门槛判断，比分数更直观且不受索引规模影响。
        """
        if not self.total or not terms:
            return []
        # 查询词去重：重复词不该重复累加分数（"猫猫猫咪"与"猫咪"应等价）。
        query_terms = list(dict.fromkeys(terms))
        query_set = set(query_terms)
        scores: Dict[int, float] = {}
        matched: Dict[int, int] = {}
        for term in query_terms:
            posting = self.postings.get(term)
            if not posting:
                continue
            df = len(posting)
            # BM25 的 idf：df 越小（词越罕见）权重越高；加 0.5 平滑避免除零与小样本抖动。
            idf = math.log(1 + (self.total - df + 0.5) / (df + 0.5))
            for chunk_id, freq in posting.items():
                length = self.doc_len[chunk_id]
                # 长度归一化：长片段天然更容易命中词，需要按平均长度做惩罚。
                denom = freq + _K1 * (1 - _B + _B * length / self.avg_len)
                scores[chunk_id] = scores.get(chunk_id, 0.0) + idf * freq * (_K1 + 1) / denom
                matched[chunk_id] = matched.get(chunk_id, 0) + 1

        min_hits = max(1, math.ceil(len(query_terms) * _MIN_QUERY_TERM_HIT_RATIO))
        ranked = [(cid, score, matched[cid]) for cid, score in scores.items()
                  if matched[cid] >= min_hits]
        ranked.sort(key=lambda x: x[1], reverse=True)
        # TODO(待确认)：`query_set` 构造后仅赋给占位变量、未参与任何计算，疑为同义词扩展或去重逻辑预留；行为保持不变，待人工确认。
        _ = query_set
        return ranked[:limit]


def tokenize(text: str) -> List[str]:
    """中文分词并过滤停用词、标点与单字（数字除外），返回小写词列表"""
    jieba = _get_jieba()
    if jieba is None:
        return _fallback_tokenize(text)
    parts = jieba.lcut(text or "")
    out = []
    for part in parts:
        # 用正则剥掉标点而不是只去首尾：分词结果常带全角符号。
        token = _PUNCT.sub("", part).strip().lower()
        if not token or token in _STOPWORDS or len(token) > 24:
            continue
        # 单字（除数字）丢弃：「猫」「狗」这类单字区分度太低，几乎命中所有片段。
        if len(token) == 1 and not token.isdigit():
            continue
        out.append(token)
    return out


def index_terms(text: str, extra_terms: Sequence[str] = ()) -> str:
    """生成片段的索引词串（写入 `kb_chunk.tokens`），`extra_terms` 补充标签等正文外的词"""
    terms = tokenize(text)
    for extra in extra_terms or ():
        terms.extend(tokenize(str(extra)))
    return " ".join(terms)


def _get_jieba():
    """惰性加载并初始化 jieba，只执行一次；未安装时返回 None（调用方退化为二元组切分）"""
    global _jieba
    if _jieba is None:
        try:
            import jieba
            # 关掉 jieba 的构建日志：它会在启动时刷屏，干扰业务日志阅读。
            jieba.setLogLevel(logging.ERROR)
            from pathlib import Path
            dict_path = Path(__file__).resolve().parent / "user_dict.txt"
            # 用户词典补充宠物领域专有词（品种、药品、症状），否则会被切碎。
            if dict_path.is_file():
                jieba.load_userdict(str(dict_path))
            jieba.initialize()
            _jieba = jieba
        except ImportError:
            logger.warning("未安装 jieba，关键词检索通道退化为字符二元组切分")
            # 用 False 而非 None 标记「已尝试且失败」，避免每次分词都重新 import 一次。
            _jieba = False
    return _jieba if _jieba else None


# 三态：None 未初始化 / False 不可用 / 模块对象 可用。
_jieba = None


def _fallback_tokenize(text: str) -> List[str]:
    """无 jieba 时的退化分词：中日韩文本按二元组切分，保证「猫癣」「耳螨」仍可命中"""
    cleaned = _PUNCT.sub(" ", (text or "").lower())
    out: List[str] = []
    for token in cleaned.split():
        if re.search(r"[\u4e00-\u9fff]", token):
            # 单个汉字没有二元组可切，直接丢弃（与 jieba 路径的去单字策略保持一致）。
            if len(token) == 1:
                continue
            out.extend(token[i:i + 2] for i in range(len(token) - 1))
        elif len(token) > 1:
            out.append(token)
    return [t for t in out if t not in _STOPWORDS]


async def get_index():
    """取得当前有效的 BM25 索引，版本不一致时重建（双重检查，加锁避免并发各建一份）"""
    global _index, _index_version
    from app.kb import store

    current = await store.version()
    if _index is not None and _index_version == current:
        return _index
    with _lock:
        # 等锁期间别的协程可能已完成重建，复查一次避免重复构建。
        if _index is not None and _index_version == current:
            return _index
        rows = await store.lexicon_rows()
        _index = LexIndex(rows)
        _index_version = current
        logger.info("BM25 关键词索引已构建：片段 %s 条，词表 %s 项",
                    _index.total, len(_index.postings))
    return _index


def invalidate() -> None:
    """标记索引失效：置空索引并把版本号设为 -1，下次 `get_index` 必然重建"""
    global _index, _index_version
    _index = None
    _index_version = -1

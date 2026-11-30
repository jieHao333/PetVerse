"""知识库持久化（PostgreSQL + pgvector）：维护 `kb_document` / `kb_chunk` / `kb_meta` 三张表，提供写入、查询与向量召回。

一致性设计：写入以 `doc_id` 为单位整体覆盖并自增 `kb_meta.version`，进程内 BM25 索引据此惰性重建。
"""

import asyncio
import json
import logging
from typing import List, Optional, Sequence

import psycopg

from app.config import settings

logger = logging.getLogger(__name__)

# TODO(待确认)：片段复合键分隔符，模块内与全仓库均未引用，复合键的拼接格式与使用方待人工确认。
CHUNK_KEY_SEP = "#"

_pool = None
_dim_checked = False

# kb_meta 的版本键：任何写操作都会 +1，读取方（lexicon）据此判断索引是否过期。
_META_VERSION = "version"


def _ddl() -> List[str]:
    """构造建表语句列表，每项都用 `IF NOT EXISTS`，既用于首次部署也用于老库升级"""
    return [
        """CREATE TABLE IF NOT EXISTS kb_document (
             doc_id      TEXT PRIMARY KEY,
             name        TEXT        NOT NULL,
             source      TEXT        NOT NULL,
             kind        TEXT        NOT NULL,
             category    TEXT        NOT NULL DEFAULT '',
             species     TEXT[]      NOT NULL DEFAULT '{}',
             tags        TEXT[]      NOT NULL DEFAULT '{}',
             sha256      TEXT        NOT NULL DEFAULT '',
             origin      TEXT        NOT NULL DEFAULT 'repo',
             file_path   TEXT,
             chunk_count INT         NOT NULL DEFAULT 0,
             char_count  INT         NOT NULL DEFAULT 0,
             created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
             updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
           )""",
        # file_path 是后加的列：老库需要 ALTER 补齐，否则原文预览/下载会一直为空。
        "ALTER TABLE kb_document ADD COLUMN IF NOT EXISTS file_path TEXT",
        # species 用 TEXT[] 存储并按数组重叠判断适用性；向量维度取自 EMBEDDING_DIM，改维度必须重建此表。
        f"""CREATE TABLE IF NOT EXISTS kb_chunk (
             id          BIGSERIAL PRIMARY KEY,
             doc_id      TEXT NOT NULL REFERENCES kb_document(doc_id) ON DELETE CASCADE,
             chunk_index INT  NOT NULL,
             section     TEXT NOT NULL DEFAULT '',
             category    TEXT NOT NULL DEFAULT '',
             species     TEXT[] NOT NULL DEFAULT '{{}}',
             content     TEXT NOT NULL,
             tokens      TEXT NOT NULL DEFAULT '',
             embedding   vector({settings.EMBEDDING_DIM}) NOT NULL
           )""",
        "CREATE INDEX IF NOT EXISTS idx_kb_chunk_doc ON kb_chunk (doc_id)",
        # HNSW + cosine 索引：近似最近邻查询，避免每次检索全表扫描。
        "CREATE INDEX IF NOT EXISTS idx_kb_chunk_embedding "
        "ON kb_chunk USING hnsw (embedding vector_cosine_ops)",
        "CREATE TABLE IF NOT EXISTS kb_meta (key TEXT PRIMARY KEY, value BIGINT NOT NULL)",
        # 版本键初始化：ON CONFLICT DO NOTHING 保证重复启动不会把已有版本重置为 0。
        f"INSERT INTO kb_meta (key, value) VALUES ('{_META_VERSION}', 0) "
        "ON CONFLICT (key) DO NOTHING",
    ]


def _init_pool():
    """同步创建连接池（非阻塞打开）"""
    from psycopg_pool import ConnectionPool

    pool = ConnectionPool(conninfo=settings.pg_dsn, min_size=settings.PG_POOL_MIN,
                          max_size=settings.PG_POOL_MAX, timeout=5.0, open=False)
    pool.open(wait=False)
    return pool


def _get_pool():
    """惰性获取连接池，首次调用时创建"""
    global _pool
    if _pool is None:
        _pool = _init_pool()
    return _pool


async def init() -> None:
    """初始化连接池并确保表结构就绪，失败时清空 `_pool` 让后续走「知识库不可用」降级"""
    global _pool
    try:
        _pool = await asyncio.to_thread(_init_pool)
        await _ensure_schema()
        logger.info("知识库表结构已就绪: kb_document / kb_chunk (dim=%s)", settings.EMBEDDING_DIM)
    except Exception:
        logger.warning("知识库存储初始化失败，知识检索将不可用", exc_info=True)
        _pool = None


async def close() -> None:
    """关闭连接池，异常忽略"""
    global _pool
    pool, _pool = _pool, None
    if pool is not None:
        try:
            await asyncio.to_thread(pool.close)
        except Exception:
            logger.warning("关闭知识库连接池异常（忽略）", exc_info=True)


def _exec(sql: str, params: Sequence = (), fetch: str = None):
    """同步执行一条 SQL，`fetch` 为 `all` / `one` 时返回结果，否则返回 None"""
    with _get_pool().connection() as conn:
        with conn.cursor() as cur:
            cur.execute(sql, params)
            if fetch == "all":
                return cur.fetchall()
            if fetch == "one":
                return cur.fetchone()
            return None


async def _run(sql: str, params: Sequence = (), fetch: str = None):
    """异步执行一条 SQL（线程池代理同步实现），不吞异常以便区分查询失败与查询为空"""
    if _pool is None:
        # 惰性初始化：脚本或测试可能未调用 init() 就直接查询。
        _get_pool()
    return await asyncio.to_thread(_exec, sql, params, fetch)


async def _ensure_schema() -> None:
    """确保表结构就绪，并校验已存在表的向量维度与 `EMBEDDING_DIM` 一致，不一致时抛 `RuntimeError`"""
    global _dim_checked
    ddl = _ddl()

    def _create():
        with _get_pool().connection() as conn:
            with conn.cursor() as cur:
                for stmt in ddl:
                    cur.execute(stmt)
                # atttypmod 即 vector(n) 里的 n；直接读系统表比解析建表语句更可靠。
                cur.execute(
                    "SELECT atttypmod FROM pg_attribute "
                    "WHERE attrelid='kb_chunk'::regclass AND attname='embedding'")
                return cur.fetchone()[0]

    typmod = await asyncio.to_thread(_create)
    # _dim_checked 保证只在第一次发现不一致时抛错，避免每条请求都抛（日志会被刷爆）。
    if typmod is not None and typmod != settings.EMBEDDING_DIM and not _dim_checked:
        _dim_checked = True
        raise RuntimeError(
            f"kb_chunk 向量列维度为 {typmod}，与当前 EMBEDDING_DIM="
            f"{settings.EMBEDDING_DIM} 不一致：请换集合或重建知识库表")


async def ensure_ready() -> None:
    """对外暴露的「确保表就绪」入口，供入库流程调用"""
    await _ensure_schema()


async def upsert_document(doc_meta: dict, chunks: List[dict], vectors: List[List[float]]) -> int:
    """写入或覆盖一篇文档及其全部片段，返回写入的片段数；片段数与向量数不一致时抛 `ValueError`"""
    await _ensure_schema()
    if len(chunks) != len(vectors):
        raise ValueError(f"片段数与向量数不一致：{len(chunks)} vs {len(vectors)}")

    insert_doc = ("INSERT INTO kb_document (doc_id, name, source, kind, category, species, "
                  "tags, sha256, origin, file_path, chunk_count, char_count, "
                  "created_at, updated_at) "
                  "VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,NOW(),NOW()) "
                  "ON CONFLICT (doc_id) DO UPDATE SET name=EXCLUDED.name, "
                  "source=EXCLUDED.source, kind=EXCLUDED.kind, category=EXCLUDED.category, "
                  "species=EXCLUDED.species, tags=EXCLUDED.tags, sha256=EXCLUDED.sha256, "
                  "origin=EXCLUDED.origin, file_path=EXCLUDED.file_path, "
                  "chunk_count=EXCLUDED.chunk_count, "
                  "char_count=EXCLUDED.char_count, updated_at=NOW()")
    insert_chunk = ("INSERT INTO kb_chunk (doc_id, chunk_index, section, category, species, "
                    "content, tokens, embedding) VALUES (%s,%s,%s,%s,%s,%s,%s,%s::vector)")

    def _write():
        with _get_pool().connection() as conn:
            with conn.transaction():
                with conn.cursor() as cur:
                    # 先删旧片段再插入：更新后片段数可能变少，仅 upsert 会残留旧片段被检索到。
                    cur.execute("DELETE FROM kb_chunk WHERE doc_id=%s", (doc_meta["doc_id"],))
                    cur.execute(insert_doc, (
                        doc_meta["doc_id"], doc_meta["name"], doc_meta["source"],
                        doc_meta["kind"], doc_meta.get("category", ""),
                        doc_meta.get("species", []), doc_meta.get("tags", []),
                        doc_meta.get("sha256", ""), doc_meta.get("origin", "repo"),
                        doc_meta.get("file_path"),
                        len(chunks), doc_meta.get("char_count", 0)))
                    for chunk, vec in zip(chunks, vectors):
                        # 向量以文本字面量 + 显式 ::vector 转换写入，避免依赖 pgvector 适配器。
                        cur.execute(insert_chunk, (
                            chunk["doc_id"], chunk["chunk_index"], chunk.get("section", ""),
                            chunk.get("category", ""), chunk.get("species", []),
                            chunk["content"], chunk.get("tokens", ""), _vec_text(vec)))
                    # 版本自增放在事务内：与数据写入同生共死，不会出现「数据变了但索引没失效」。
                    cur.execute(f"UPDATE kb_meta SET value = value + 1 WHERE key='{_META_VERSION}'")

    await asyncio.to_thread(_write)
    return len(chunks)


async def delete_document(doc_id: str) -> bool:
    """删除一篇文档（片段经外键级联删除），返回是否确实删除"""
    await _ensure_schema()

    def _delete():
        with _get_pool().connection() as conn:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM kb_document WHERE doc_id=%s", (doc_id,))
                # rowcount 必须在执行下一条 SQL 前取，否则会被覆盖。
                deleted = cur.rowcount
                if deleted:
                    cur.execute(
                        f"UPDATE kb_meta SET value = value + 1 WHERE key='{_META_VERSION}'")
                return deleted

    return bool(await asyncio.to_thread(_delete))


async def clear_all() -> int:
    """清空全部文档（片段级联删除），返回被删除的文档数"""
    await _ensure_schema()

    def _clear():
        with _get_pool().connection() as conn:
            with conn.cursor() as cur:
                cur.execute("DELETE FROM kb_document")
                deleted = cur.rowcount
                cur.execute(f"UPDATE kb_meta SET value = value + 1 WHERE key='{_META_VERSION}'")
                return deleted

    return int(await asyncio.to_thread(_clear) or 0)


async def list_documents(page: int = 1, size: int = 20,
                         keyword: str = "") -> tuple[List[dict], int]:
    """分页查询文档列表，`keyword` 模糊匹配文档名 / 来源 / 分类 / doc_id，返回 `(items, total)`"""
    await _ensure_schema()
    # 服务端夹取范围：前端传 0 / 负数 / 超大值都不应导致 SQL 报错或全表拉取。
    page = max(1, int(page or 1))
    size = min(100, max(1, int(size or 20)))

    where, params = "", []
    needle = (keyword or "").strip()
    if needle:
        # 四个字段任一命中即可；统一 lower() 让大小写不敏感（doc_id 常含英文）。
        where = ("WHERE lower(name) LIKE lower(%s) OR lower(source) LIKE lower(%s) "
                 "OR lower(category) LIKE lower(%s) OR lower(doc_id) LIKE lower(%s)")
        like = f"%{needle}%"
        params = [like, like, like, like]

    total = await _run(f"SELECT count(*) FROM kb_document {where}",
                       tuple(params), "one")
    rows = await _run(
        f"SELECT doc_id, name, source, kind, category, species, tags, chunk_count, "
        f"       char_count, origin, sha256, file_path, EXTRACT(EPOCH FROM updated_at)::bigint "
        f"FROM kb_document {where} "
        f"ORDER BY updated_at DESC, doc_id LIMIT %s OFFSET %s",
        tuple(params) + (size, (page - 1) * size), "all") or []
    items = [{"docId": r[0], "name": r[1], "source": r[2], "kind": r[3], "category": r[4],
              "species": r[5] or [], "tags": r[6] or [], "chunkCount": r[7], "charCount": r[8],
              "origin": r[9],
              # 哈希只回传前 12 位：完整值用于内部比对，前端用不到且太长。
              "sha256": (r[10] or "")[:12], "filePath": r[11],
              "updatedAt": int(r[12] or 0)}
             for r in rows]
    return items, int(total[0]) if total else 0


async def document_chunks(doc_id: str) -> List[dict]:
    """列出某文档的全部片段（按 `chunk_index` 升序），返回 chunkIndex / section / content / chars / tokenCount"""
    await _ensure_schema()
    rows = await _run(
        "SELECT chunk_index, section, content, tokens FROM kb_chunk "
        "WHERE doc_id=%s ORDER BY chunk_index", (doc_id,), "all") or []
    return [{"chunkIndex": r[0], "section": r[1], "content": r[2],
             "chars": len(r[2] or ""), "tokenCount": len((r[3] or "").split())}
            for r in rows]


async def get_document(doc_id: str) -> Optional[dict]:
    """查询单篇文档的元信息（不含片段），不存在时返回 None"""
    rows = await _run("SELECT doc_id, name, source, kind, sha256, file_path, origin "
                      "FROM kb_document WHERE doc_id=%s", (doc_id,), "all")
    if not rows:
        return None
    r = rows[0]
    return {"docId": r[0], "name": r[1], "source": r[2], "kind": r[3], "sha256": r[4],
            "filePath": r[5], "origin": r[6]}


async def document_exists(doc_id: str, sha256: str) -> bool:
    """判断文档是否已存在且内容未变（增量导入的跳过依据）"""
    rows = await _run("SELECT sha256 FROM kb_document WHERE doc_id=%s", (doc_id,), "all")
    return bool(rows) and rows[0][0] == sha256


async def stats() -> dict:
    """统计知识库规模，返回文档数 / 片段数 / 正文字符数"""
    await _ensure_schema()
    row = await _run("SELECT (SELECT count(*) FROM kb_document), "
                     "(SELECT count(*) FROM kb_chunk), "
                     "(SELECT COALESCE(sum(length(content)),0) FROM kb_chunk)", (), "one")
    return {"documents": int(row[0]), "chunks": int(row[1]), "chars": int(row[2])}


async def version() -> int:
    """读取知识库版本戳，每次写入或删除都会 +1，无记录时返回 0"""
    await _ensure_schema()
    row = await _run(f"SELECT value FROM kb_meta WHERE key='{_META_VERSION}'", (), "one")
    return int(row[0]) if row else 0


async def all_contents() -> List[str]:
    """取出全部片段正文（评测脚本校验期望子串时使用），全量加载仅适用于规模有限的场景"""
    await _ensure_schema()
    rows = await _run("SELECT content FROM kb_chunk", (), "all") or []
    return [r[0] for r in rows]


async def lexicon_rows() -> List[tuple]:
    """取出 BM25 索引所需的 `(id, tokens)`，按 id 升序保证索引构建结果稳定可复现"""
    await _ensure_schema()
    return await _run("SELECT id, tokens FROM kb_chunk ORDER BY id", (), "all") or []


async def dense_search(vector: Sequence[float], k: int) -> List[dict]:
    """向量召回：按余弦距离取最近的 k 个片段，`sim` 为余弦相似度（`<=>` 返回距离需换算）"""
    await _ensure_schema()
    sql = ("SELECT id, doc_id, chunk_index, section, category, species, content, "
           "       1 - (embedding <=> %s::vector) AS sim "
           "FROM kb_chunk ORDER BY embedding <=> %s::vector LIMIT %s")
    vec = _vec_text(vector)
    rows = await _run(sql, (vec, vec, int(k)), "all") or []
    # 注意 SELECT 里要算 sim，ORDER BY 里也要给参数：两个占位符对应同一个向量。
    return [{"chunk_id": r[0], "doc_id": r[1], "chunk_index": r[2], "section": r[3],
             "category": r[4], "species": r[5] or [], "content": r[6],
             "sim": float(r[7]) if r[7] is not None else 0.0, "tokens": ""}
            for r in rows]


async def chunks_by_ids(chunk_ids: Sequence[int]) -> List[dict]:
    """按片段 ID 批量回填完整信息（含所属文档的标题 / 来源），避免各通道分别 JOIN 文档表"""
    if not chunk_ids:
        return []
    await _ensure_schema()
    rows = await _run(
        "SELECT c.id, c.doc_id, c.chunk_index, c.section, c.category, c.species, c.content, "
        "       d.name, d.source, d.kind, d.category "
        "FROM kb_chunk c JOIN kb_document d ON d.doc_id = c.doc_id "
        "WHERE c.id = ANY(%s)", (list(chunk_ids),), "all") or []
    return [{"chunk_id": r[0], "doc_id": r[1], "chunk_index": r[2], "section": r[3],
             # 片段自身 category 为空时回落到文档级分类，保证引用面板总有分类可显示。
             "category": r[4] or r[10] or "", "species": r[5] or [], "content": r[6],
             "doc_title": r[7], "source": r[8], "kind": r[9], "tokens": ""}
            for r in rows]


def _vec_text(vector: Sequence[float]) -> str:
    """把向量转成 pgvector 文本字面量，每个分量固定保留 7 位小数"""
    return "[" + ",".join(f"{float(v):.7f}" for v in vector) + "]"


def json_default(obj):
    """JSON 序列化的默认编码器，保留中文"""
    return json.dumps(obj, ensure_ascii=False)

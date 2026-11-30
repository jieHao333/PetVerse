"""对话内写操作的幂等保护：同一轮里相同工具 + 相同参数最多真正执行一次，命中直接重放上次结果。

只缓存成功结果（失败多为瞬时故障，应当真正重试）；key 带 `run_id`，跨轮次不会误判「用户就是想再加一件」。
缓存是进程内的，多 worker 重试落到别的进程会再执行一次、只降低概率；强保证需要下游支持幂等键。
"""

import hashlib
import json
import logging
import time
from typing import Any, Dict, Optional, Tuple

logger = logging.getLogger(__name__)

# 缓存条目存活时间：足够覆盖一次请求 + 重试；再长只会白占内存。
_TTL_SECONDS = 900.0
# 容量上限：超过就整体清理过期项，仍超限则清空（宁可少去重，也不要无限增长）。
_MAX_ENTRIES = 4096

# key -> (写入时间, 结果文本)
_CACHE: Dict[str, Tuple[float, str]] = {}


def _fingerprint(tool: str, args: Dict[str, Any]) -> str:
    """把「工具名 + 参数」压成稳定指纹，参数顺序不同但语义相同时指纹一致。"""
    try:
        raw = json.dumps(args, ensure_ascii=False, sort_keys=True, default=str)
    except Exception:
        raw = str(args)
    return hashlib.sha1(f"{tool}|{raw}".encode("utf-8")).hexdigest()


def _key(run_id: str, tool: str, args: Dict[str, Any]) -> str:
    """拼接缓存 key，`run_id` 为空时返回空串表示不做去重。"""
    if not run_id:
        return ""
    return f"{run_id}:{_fingerprint(tool, args)}"


def _sweep(now: float) -> None:
    """清理过期条目，容量仍超限时整体清空。"""
    expired = [k for k, (ts, _) in _CACHE.items() if now - ts > _TTL_SECONDS]
    for key in expired:
        _CACHE.pop(key, None)
    if len(_CACHE) > _MAX_ENTRIES:
        logger.warning("幂等缓存超过上限，整体清空: size=%s", len(_CACHE))
        _CACHE.clear()


def get(run_id: str, tool: str, args: Dict[str, Any]) -> Optional[str]:
    """查询本轮是否已成功执行过同一操作，未执行过或已过期时返回 None。"""
    key = _key(run_id, tool, args)
    if not key:
        return None
    item = _CACHE.get(key)
    if item is None:
        return None
    ts, result = item
    if time.time() - ts > _TTL_SECONDS:
        _CACHE.pop(key, None)
        return None
    return result


def put(run_id: str, tool: str, args: Dict[str, Any], result: str) -> None:
    """记录一次成功执行；`result` 命中时会原样重放给模型，保证模型看到一致的信息。"""
    key = _key(run_id, tool, args)
    if not key:
        return
    now = time.time()
    if len(_CACHE) >= _MAX_ENTRIES:
        _sweep(now)
    _CACHE[key] = (now, result)


def clear() -> None:
    """清空缓存（仅供测试与排障使用）。"""
    _CACHE.clear()

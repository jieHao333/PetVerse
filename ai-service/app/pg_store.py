"""健康评估报告与温层缓存的 PostgreSQL 存储：`pet_health_report` 与 `ai_cache`。

与 `app.persistence`（会话与消息）分开，是因为两者可靠性要求不同——这里的数据全部可降级。
"""

import asyncio
import json
import logging
from typing import List, Optional

from app.config import settings

logger = logging.getLogger(__name__)

_pool = None


def _init_pool_sync():
    """同步创建连接池（供 `asyncio.to_thread` 调用），`open(wait=True)` 让连通性或认证问题在启动期就暴露。"""
    from psycopg_pool import ConnectionPool

    pool = ConnectionPool(
        conninfo=settings.pg_dsn,
        min_size=settings.PG_POOL_MIN,
        max_size=settings.PG_POOL_MAX,
        open=False,
    )
    pool.open(wait=True, timeout=5)
    return pool


async def init() -> None:
    """初始化连接池；失败时健康报告与温层缓存降级为不可用。"""
    global _pool
    try:
        _pool = await asyncio.to_thread(_init_pool_sync)
        logger.info("PostgreSQL 连接池已初始化: %s@%s:%s/%s",
                    settings.PG_USER, settings.PG_HOST, settings.PG_PORT, settings.PG_DB)
    except Exception:
        logger.warning("PostgreSQL 连接池初始化失败，健康报告持久化/缓存将降级", exc_info=True)
        _pool = None


async def close() -> None:
    """关闭连接池。"""
    global _pool
    if _pool is not None:
        try:
            await asyncio.to_thread(_pool.close)
        except Exception:
            logger.warning("关闭 PostgreSQL 连接池异常（忽略）", exc_info=True)
        _pool = None


def available() -> bool:
    """连接池是否已初始化，True 表示可以尝试读写。"""
    return _pool is not None


async def _run(sql: str, params: tuple, fetch: bool = False):
    """执行单条 SQL，`fetch=True` 时返回查询结果行；连接池未初始化时返回 None。

    异常透传，由各业务函数捕获降级。
    """
    if _pool is None:
        return None

    def _exec():
        with _pool.connection() as conn:
            with conn.cursor() as cur:
                cur.execute(sql, params)
                return cur.fetchall() if fetch else None

    return await asyncio.to_thread(_exec)


async def save_health_report(user_id: int, pet_id: int, score: int,
                             level: str, payload: dict) -> None:
    """保存一次健康评估结果（只追加不更新，便于对比趋势）；`payload` 落 JSONB 供回放。"""
    sql = ("INSERT INTO pet_health_report (user_id, pet_id, score, level, payload) "
           "VALUES (%s, %s, %s, %s, %s::jsonb)")
    try:
        await _run(sql, (user_id, pet_id, score, level,
                         json.dumps(payload, ensure_ascii=False)))
    except Exception:
        logger.warning("保存健康评估报告失败（忽略）", exc_info=True)


async def list_health_reports(user_id: int, pet_id: int, limit: int = 10) -> List[dict]:
    """查询宠物的历史健康报告（最近在前）；`user_id` 兼作归属校验，失败时返回空列表。"""
    sql = ("SELECT id, score, level, payload, "
           "EXTRACT(EPOCH FROM create_time)::bigint AS ts "
           "FROM pet_health_report WHERE user_id=%s AND pet_id=%s "
           "ORDER BY create_time DESC, id DESC LIMIT %s")
    try:
        rows = await _run(sql, (user_id, pet_id, limit), fetch=True)
    except Exception:
        logger.warning("查询健康评估历史失败（降级为空）", exc_info=True)
        return []
    reports = []
    for r in rows or []:
        payload = r[3]
        # 兼容驱动返回字符串的情况（未注册 JSONB 适配器时会出现）。
        if isinstance(payload, str):
            try:
                payload = json.loads(payload)
            except (TypeError, ValueError):
                payload = {}
        reports.append({"id": r[0], "score": r[1], "level": r[2],
                        "report": payload, "createTime": int(r[4] or 0)})
    return reports


async def cache_get(cache_key: str) -> Optional[dict]:
    """读取温层缓存，仅返回未过期的行；不存在、过期或读取失败均返回 None。"""
    # 过期判断放在 SQL 里，避免把过期数据带出数据库。
    sql = "SELECT payload FROM ai_cache WHERE cache_key=%s AND expire_time > NOW()"
    try:
        rows = await _run(sql, (cache_key,), fetch=True)
    except Exception:
        logger.warning("读取 AI 缓存失败（忽略）", exc_info=True)
        return None
    if not rows:
        return None
    payload = rows[0][0]
    if isinstance(payload, str):
        try:
            payload = json.loads(payload)
        except (TypeError, ValueError):
            return None
    return payload


async def cache_set(cache_key: str, payload: dict, ttl_seconds: int) -> None:
    """写入温层缓存（同键覆盖并刷新过期时间），`ttl_seconds <= 0` 视为不缓存。"""
    if ttl_seconds <= 0:
        return
    sql = ("INSERT INTO ai_cache (cache_key, payload, expire_time) "
           "VALUES (%s, %s::jsonb, NOW() + (%s || ' seconds')::interval) "
           "ON CONFLICT (cache_key) DO UPDATE SET payload=EXCLUDED.payload, "
           "expire_time=EXCLUDED.expire_time")
    try:
        await _run(sql, (cache_key, json.dumps(payload, ensure_ascii=False), str(ttl_seconds)))
    except Exception:
        logger.warning("写入 AI 缓存失败（忽略）", exc_info=True)

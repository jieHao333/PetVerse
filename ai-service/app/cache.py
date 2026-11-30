"""两级缓存门面与单飞（single-flight）并发控制。

把 Redis 热缓存与 PostgreSQL 温缓存组合成对上层透明的两级缓存，并提供按 key 粒度的单飞锁：
同一 key 并发未命中时只让一个请求真正回源计算，其余等待并复用结果。
"""

import asyncio
import random
from contextlib import asynccontextmanager
from typing import Optional

from app import memory, pg_store

# 值形如 {"lock": asyncio.Lock, "waiters": int}；用「引用计数 + 到期摘除」而非固定字典：key 数量随用户增长无上限，不回收会持续泄漏内存。
_flights: dict = {}

_flights_lock = asyncio.Lock()

# TTL 抖动比例：同一批写入的 key 若过期时间完全一致会集中失效同时回源，加 0~10% 随机偏移打散。
_TTL_JITTER_RATIO = 0.1


@asynccontextmanager
async def single_flight(cache_key: str):
    """按 key 的异步单飞锁，`async with` 内即临界区。

    进入时登记等待者，退出时递减；最后一个等待者离开时摘除该 key 的锁对象。
    """
    async with _flights_lock:
        flight = _flights.get(cache_key)
        if flight is None:
            flight = {"lock": asyncio.Lock(), "waiters": 0}
            _flights[cache_key] = flight
        flight["waiters"] += 1
    try:
        async with flight["lock"]:
            yield
    finally:
        # 用「登记/注销配对」而非直接删 key：若直接删除，仍在排队的等待者会持有旧锁对象，新请求又新建一把锁，串行化失效。
        async with _flights_lock:
            flight["waiters"] -= 1
            if flight["waiters"] <= 0:
                _flights.pop(cache_key, None)


async def get_hot(cache_key: str) -> Optional[dict]:
    """读热缓存（仅 Redis），未命中或 Redis 不可用时返回 None。"""
    return await memory.cache_get(cache_key)


async def set_hot(cache_key: str, payload: dict, ttl: int) -> None:
    """写热缓存（仅 Redis），`ttl` 为过期秒数。"""
    await memory.cache_set(cache_key, payload, ttl)


async def get_cached(cache_key: str) -> Optional[dict]:
    """读两级缓存：先 Redis，未命中再回落 PostgreSQL，两级都未命中时返回 None。"""
    cached = await memory.cache_get(cache_key)
    if cached is not None:
        return cached
    return await pg_store.cache_get(cache_key)


async def set_cached(cache_key: str, payload: dict, ttl: int) -> None:
    """双写两级缓存（并行写，互不阻塞），`ttl` 为过期秒数，实际写入值附带抖动。"""
    ttl_with_jitter = ttl + random.randint(0, max(1, int(ttl * _TTL_JITTER_RATIO)))
    await asyncio.gather(
        memory.cache_set(cache_key, payload, ttl_with_jitter),
        pg_store.cache_set(cache_key, payload, ttl_with_jitter),
    )

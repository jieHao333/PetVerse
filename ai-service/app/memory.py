"""Redis 接入层（热缓存 + 并发计数）。

所有方法故障即降级：读返回 None、写静默失败，让上层退化为「缓存未命中」或「进程内计数」。
注意本模块是 Redis；`app.memstore` 才是 LangGraph 长期记忆（PostgreSQL），两者互不相干。
"""

import json
import logging
from typing import Optional

import redis.asyncio as aredis
# redis 的 TimeoutError/ConnectionError 并不继承内置同名异常，必须显式按别名捕获，否则专属提示永远走不进。
from redis.exceptions import AuthenticationError
from redis.exceptions import ConnectionError as RedisConnectionError
from redis.exceptions import TimeoutError as RedisTimeoutError

from app.config import settings

logger = logging.getLogger(__name__)

_pool: Optional[aredis.ConnectionPool] = None
_client: Optional[aredis.Redis] = None


def init() -> None:
    """创建 Redis 连接池与客户端（惰性连接，此时不发起网络请求）。"""
    global _pool, _client
    _pool = aredis.ConnectionPool(
        host=settings.REDIS_HOST,
        port=settings.REDIS_PORT,
        # 空密码要转成 None：传空串会被 redis-py 当作「需要 AUTH」而触发无谓的鉴权失败。
        password=settings.REDIS_PASSWORD or None,
        db=settings.REDIS_DB,
        decode_responses=True,
        max_connections=50,
        socket_timeout=3,
        socket_connect_timeout=2,
        # 显式指定 RESP2 协议，避免不同 redis-py 版本的默认协议差异影响连接行为。
        protocol=2,
    )
    _client = aredis.Redis(connection_pool=_pool)


async def check_connection() -> bool:
    """启动期连通性自检：只探测不阻断，失败时缓存与并发计数降级。"""
    if _client is None:
        logger.error("Redis 未初始化，结果缓存与并发计数将降级")
        return False
    try:
        await _client.ping()
        logger.info("Redis 连接正常: %s:%s db=%s",
                    settings.REDIS_HOST, settings.REDIS_PORT, settings.REDIS_DB)
        return True
    except AuthenticationError:
        # 认证失败常见于「服务端未设密码、客户端却配了非空值」，排查方向直接写进日志。
        logger.error(
            "Redis 认证失败：Python 侧配置了 REDIS_PASSWORD，但 Redis 未启用密码或密码不一致。"
            "服务器 Redis 没有密码时请将 ai-service/.env 的 REDIS_PASSWORD 留空；"
            "已启用密码时请与 requirepass / ACL 配置保持一致。地址: %s:%s db=%s",
            settings.REDIS_HOST, settings.REDIS_PORT, settings.REDIS_DB,
            exc_info=True)
        return False
    except (TimeoutError, RedisTimeoutError):
        # 典型场景：Windows 上 localhost 先解析成 ::1，而本地 Redis 只听 IPv4，
        # 连 ::1 被拒要耗约 2s，正好把 socket_connect_timeout 撑满，表现为「超时」而非「拒绝」。
        logger.error(
            "Redis 连接超时：%s:%s db=%s。若 Redis 与本服务同机，请把 REDIS_HOST 写成 127.0.0.1 "
            "而不是 localhost（localhost 会先走 IPv6 ::1，本地 Redis 通常只监听 IPv4）；"
            "若 Redis 在其它机器或容器内，请确认地址可达、端口已放通、防火墙未丢包。",
            settings.REDIS_HOST, settings.REDIS_PORT, settings.REDIS_DB,
            exc_info=True)
        return False
    except (ConnectionError, ConnectionRefusedError, RedisConnectionError):
        logger.error(
            "Redis 连接被拒绝：%s:%s db=%s。请确认 Redis 已启动、端口正确，"
            "且 bind 地址允许当前来源访问（bind 127.0.0.1 只接受本机连接）。",
            settings.REDIS_HOST, settings.REDIS_PORT, settings.REDIS_DB,
            exc_info=True)
        return False
    except Exception:
        logger.error("Redis 连接失败（结果缓存 / 并发计数将降级）: %s:%s db=%s",
                     settings.REDIS_HOST, settings.REDIS_PORT, settings.REDIS_DB,
                     exc_info=True)
        return False


async def close() -> None:
    """关闭客户端与连接池，异常仅记日志。"""
    global _pool, _client
    if _client is not None:
        try:
            await _client.aclose()
        except Exception:
            logger.warning("关闭 Redis 客户端异常（忽略）", exc_info=True)
        _client = None
    if _pool is not None:
        try:
            await _pool.aclose()
        except Exception:
            logger.warning("关闭 Redis 连接池异常（忽略）", exc_info=True)
        _pool = None


async def cache_get(key: str) -> Optional[dict]:
    """读取 JSON 缓存，键不存在、未初始化或解析失败时返回 None（等价于未命中）。"""
    if _client is None:
        return None
    try:
        raw = await _client.get(key)
        return json.loads(raw) if raw else None
    except Exception:
        logger.warning("读取 Redis 缓存失败（忽略）: %s", key, exc_info=True)
        return None


async def cache_set(key: str, value: dict, ttl: int) -> None:
    """写入 JSON 缓存，`ttl <= 0` 视为不缓存，避免写出永不失效的脏数据。"""
    if _client is None or ttl <= 0:
        return
    try:
        await _client.set(key, json.dumps(value, ensure_ascii=False), ex=ttl)
    except Exception:
        logger.warning("写入 Redis 缓存失败（忽略）: %s", key, exc_info=True)


async def cache_delete(key: str) -> None:
    """删除缓存键，不存在时静默通过。"""
    if _client is None:
        return
    try:
        await _client.delete(key)
    except Exception:
        logger.warning("删除 Redis 缓存失败（忽略）: %s", key, exc_info=True)


def available() -> bool:
    """Redis 客户端是否已初始化；仅代表配置就绪，不代表当前网络可达。"""
    return _client is not None


async def eval_script(script: str, key: str, *args) -> Optional[int]:
    """原子执行一段 Lua 脚本；并发计数的读-改-写必须原子，否则高并发下会超卖名额。

    `key` 作为 `KEYS[1]`、`*args` 依次作为 `ARGV` 传入，返回整数结果；异常透传给调用方降级。
    """
    if _client is None:
        return None
    result = await _client.eval(script, 1, key, *args)
    return int(result) if result is not None else None


async def get_int(key: str) -> Optional[int]:
    """读取整数计数；键不存在或未初始化时返回 None，调用方需区分「0」与「不知道」，异常透传降级。"""
    if _client is None:
        return None
    raw = await _client.get(key)
    return int(raw) if raw is not None else None

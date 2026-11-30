"""长期记忆存储（LangGraph PostgresStore），按「用户 / 宠物」两级命名空间保存跨会话记忆。

命名空间层级固定、靠下标定位，勿调整顺序：`("petverse", "user_mem", "<user_id>")` 为用户级，
`("petverse", "pet_mem", "<user_id>", "<pet_id>")` 为宠物级；异步接口经线程池代理同步实现以适配 Windows。
"""

import asyncio
import logging
import time
from typing import Any, Optional

from langgraph.store.base import BaseStore
from langgraph.store.postgres import PostgresStore
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

from app.config import settings

logger = logging.getLogger(__name__)

_POOL_MIN = 1
_POOL_MAX = 2
_POOL_TIMEOUT = 5.0
_SETUP_RETRY_COOLDOWN = 30.0

# 命名空间根，便于同一库里与其他 LangGraph 应用隔离。
_ROOT_NS = "petverse"


def user_ns(user_id: int) -> tuple[str, ...]:
    """用户级记忆命名空间（三元组）。"""
    return (_ROOT_NS, "user_mem", str(user_id))


def pet_ns(user_id: int, pet_id: int) -> tuple[str, ...]:
    """宠物级记忆命名空间（四元组）；`user_id` 在 `pet_id` 之前，使同一用户的宠物记忆聚在同一前缀下。"""
    return (_ROOT_NS, "pet_mem", str(user_id), str(pet_id))


def user_prefix(user_id: int) -> tuple[str, ...]:
    """用户记忆的检索前缀，用于按前缀列出该用户全部用户级记忆。"""
    return (_ROOT_NS, "user_mem", str(user_id))


def pet_prefix(user_id: int) -> tuple[str, ...]:
    """宠物记忆的检索前缀，覆盖该用户所有宠物。"""
    return (_ROOT_NS, "pet_mem", str(user_id))


class _ThreadedStore(PostgresStore):
    """把 `PostgresStore` 的同步实现桥接成异步接口。

    Windows 下 psycopg 异步连接不可用，异步方法统一经线程池调用同步实现并静默降级，与 `checkpoint._ThreadedMemorySaver` 同因同治。
    """

    def __init__(self, pool: ConnectionPool) -> None:
        super().__init__(conn=pool)
        self._ready = False
        self._last_setup = 0.0

    async def _ensure_ready(self) -> bool:
        """确保 store 表已建好（带冷却的惰性建表），返回是否可读写。"""
        if self._ready:
            return True
        if time.monotonic() - self._last_setup < _SETUP_RETRY_COOLDOWN:
            return False
        self._last_setup = time.monotonic()
        try:
            await asyncio.to_thread(self.setup)
            self._ready = True
            logger.info("LangGraph 长期记忆 store 表已就绪")
        except Exception:
            logger.warning("LangGraph store 表初始化失败(长期记忆暂不可用, %ss 后自动重试)",
                           int(_SETUP_RETRY_COOLDOWN), exc_info=True)
        return self._ready

    async def ensure_ready(self) -> bool:
        """显式触发建表，供启动阶段主动初始化使用。"""
        return await self._ensure_ready()

    async def aget(self, namespace: tuple, key: str, *, refresh_ttl=None):
        """按命名空间 + `key` 读取单条记忆，不存在或读取失败时返回 None。"""
        if not await self._ensure_ready():
            return None
        try:
            return await asyncio.to_thread(self.get, namespace, key)
        except Exception:
            logger.warning("读取长期记忆失败(忽略): ns=%s key=%s", namespace, key, exc_info=True)
            return None

    async def asearch(self, namespace_prefix: tuple, /, *, query=None,
                      filter=None, limit: int = 10, offset: int = 0,
                      refresh_ttl=None) -> list:
        """按命名空间前缀列出记忆条目，`limit` 限制条数，不可用时返回空列表。

        只做前缀枚举，不使用 `query` 语义检索、也不应用 `filter`：每个命名空间下条目很少，全量取出更简单可控，参数保留只为满足 `BaseStore` 签名。
        """
        if not await self._ensure_ready():
            return []
        try:
            return list(await asyncio.to_thread(
                lambda: self.search(namespace_prefix, limit=limit, offset=offset)))
        except Exception:
            logger.warning("检索长期记忆失败(降级为空): ns=%s", namespace_prefix, exc_info=True)
            return []

    async def aput(self, namespace: tuple, key: str, value: dict,
                   index=None, *, ttl=None) -> None:
        """写入 / 覆盖一条记忆；`key` 新增用 uuid、更新沿用原 key，长期记忆不设 TTL。"""
        if not await self._ensure_ready():
            return
        try:
            await asyncio.to_thread(self.put, namespace, key, value)
        except Exception:
            logger.warning("写入长期记忆失败(忽略): ns=%s key=%s", namespace, key, exc_info=True)

    async def adelete(self, namespace: tuple, key: str) -> None:
        """删除一条记忆，失败静默忽略。"""
        if not await self._ensure_ready():
            return
        try:
            await asyncio.to_thread(self.delete, namespace, key)
        except Exception:
            logger.warning("删除长期记忆失败(忽略): ns=%s key=%s", namespace, key, exc_info=True)


_store: Optional[_ThreadedStore] = None
_pool: Optional[ConnectionPool] = None


def _init_sync() -> None:
    """同步创建连接池与 store（供 `asyncio.to_thread` 调用）。"""
    global _pool, _store
    pool = ConnectionPool(
        conninfo=settings.pg_dsn,
        min_size=_POOL_MIN,
        max_size=_POOL_MAX,
        timeout=_POOL_TIMEOUT,
        kwargs={"autocommit": True, "prepare_threshold": 0, "row_factory": dict_row},
        open=False,
    )
    pool.open(wait=False)
    _pool = pool
    _store = _ThreadedStore(pool)


async def init() -> None:
    """初始化 store；失败时长期记忆整体降级为不可用，不影响对话。"""
    global _store
    try:
        await asyncio.to_thread(_init_sync)
        logger.info("LangGraph 长期记忆 store 已初始化(PostgreSQL): %s@%s:%s/%s",
                    settings.PG_USER, settings.PG_HOST, settings.PG_PORT, settings.PG_DB)
        if _store is not None and settings.PG_AUTO_CREATE_TABLES:
            await _store.ensure_ready()
    except Exception:
        logger.warning("LangGraph 长期记忆 store 初始化失败,长期记忆将降级为不可用", exc_info=True)
        _store = None


async def close() -> None:
    """关闭连接池并清空 store 引用。"""
    global _pool, _store
    pool, _pool, _store = _pool, None, None
    if pool is not None:
        try:
            await asyncio.to_thread(pool.close)
        except Exception:
            logger.warning("关闭 LangGraph store 连接池异常(忽略)", exc_info=True)


def get_store() -> Optional[BaseStore]:
    """获取 store 实例，供图编译注入与路由层直接使用；未初始化成功时返回 None。"""
    return _store


def available() -> bool:
    """store 是否可用；仅代表对象已创建，不代表 PG 可达。"""
    return _store is not None

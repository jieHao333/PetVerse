"""下游业务微服务 HTTP 客户端。

读接口失败一律降级为空结果，写接口保留业务错误由调用方如实告知用户；
服务间身份靠 `X-Internal-Token` + `X-User-Id`，不能只依赖来源 IP 判断。
"""

import logging
from typing import Any, List, Optional

import httpx

from app.config import settings
from app.service_discovery import discovery

logger = logging.getLogger(__name__)


def _identity_headers(user_id: int) -> dict:
    """构造服务间调用的身份头；令牌未配置时不发送，`user_id` 为 0 表示匿名或系统调用"""
    headers: dict = {}
    token = settings.INTERNAL_TOKEN.strip()
    if token:
        headers["X-Internal-Token"] = token
    # 只在有效用户下注入：user_id=0 表示匿名/系统调用，带上反而会被下游判为非法。
    if user_id and user_id > 0:
        headers["X-User-Id"] = str(user_id)
    return headers


class BizClient:
    """业务微服务客户端：连接池惰性创建并全进程复用，停机时由生命周期钩子关闭"""

    def __init__(self) -> None:
        self._client: Optional[httpx.AsyncClient] = None

    def _get_client(self) -> httpx.AsyncClient:
        """获取共享的异步 HTTP 客户端，首次调用时按配置创建"""
        if self._client is None:
            self._client = httpx.AsyncClient(
                timeout=settings.HTTP_TIMEOUT,
                limits=httpx.Limits(max_connections=50, max_keepalive_connections=10),
            )
        return self._client

    async def close(self) -> None:
        """关闭连接池；异常仅记录日志，不影响停机流程"""
        if self._client is not None:
            try:
                await self._client.aclose()
            except Exception:
                logger.warning("关闭业务服务 HTTP 连接池异常（忽略）", exc_info=True)
            self._client = None

    async def get(self, service_name: str, path: str, params: dict = None,
                  user_id: int = 0) -> Any:
        """发起一次 GET 并解包统一报文。

        读接口失败降级为 None；报文兼容 `{code,msg,data}` 与裸数据两种形态。
        """
        headers = _identity_headers(user_id)
        try:
            base_url = await discovery.resolve(service_name)
            resp = await self._get_client().get(base_url + path, params=params, headers=headers)
            if resp.status_code != 200:
                logger.warning("业务接口返回非 200: %s%s -> %s", base_url, path, resp.status_code)
                return None
            body = resp.json()
            # 兼容两种响应：标准 {code,msg,data} 报文与直接返回裸数据的老接口。
            if isinstance(body, dict) and "code" in body:
                return body.get("data") if body.get("code") == 200 else None
            return body
        except Exception:
            logger.warning("业务接口调用失败（降级为空）: service=%s path=%s", service_name, path, exc_info=True)
            return None


    async def request(self, method: str, service_name: str, path: str, *,
                      json: Optional[dict] = None, params: Optional[dict] = None,
                      user_id: int = 0) -> dict:
        """发起一次写请求并保留下游业务错误，写操作不能失败当成功。

        返回 `{"ok", "code", "msg", "data"}`，网络异常与超时同样落成 `code=500` 的中文提示。
        """
        headers = _identity_headers(user_id)
        try:
            base_url = await discovery.resolve(service_name)
            resp = await self._get_client().request(
                method, base_url + path, json=json, params=params, headers=headers)
        except Exception:
            logger.warning("业务写接口调用失败: %s service=%s path=%s", method, service_name, path, exc_info=True)
            return {"ok": False, "code": 500, "msg": "服务暂时不可用，请稍后再试", "data": None}

        if resp.status_code != 200:
            logger.warning("业务写接口返回非 200: %s %s%s -> %s", method, base_url, path, resp.status_code)
            return {"ok": False, "code": resp.status_code,
                    "msg": f"服务返回异常（{resp.status_code}），请稍后再试", "data": None}

        try:
            body = resp.json()
        except Exception:
            logger.warning("业务写接口响应无法解析: %s %s%s", method, base_url, path, exc_info=True)
            return {"ok": False, "code": 500, "msg": "服务响应异常，请稍后再试", "data": None}

        # 标准 {code,msg,data} 报文：业务码非 200 视为失败，但 msg 原样透出（如「库存不足」）。
        if isinstance(body, dict) and "code" in body:
            ok = body.get("code") == 200
            return {
                "ok": ok,
                "code": int(body.get("code") or 500),
                "msg": str(body.get("msg") or ("操作成功" if ok else "操作失败")),
                "data": body.get("data"),
            }
        # 少数老接口直接返回裸数据，视为成功。
        return {"ok": True, "code": 200, "msg": "操作成功", "data": body}

    async def get_my_pets(self, user_id: int) -> List[dict]:
        """查询用户名下的宠物档案列表，失败或无数据时返回空列表"""
        data = await self.get(settings.PET_SERVICE_NAME, "/pet/my-list", user_id=user_id)
        return data if isinstance(data, list) else []


    async def get_hot_posts(self, limit: int = 8, user_id: int = 0) -> List[dict]:
        """查询社区热门动态（按热度排序），`user_id` 供下游做可见性过滤；失败时返回空列表"""
        data = await self.get(settings.SPACE_SERVICE_NAME, "/space/page",
                              params={"sort": "hot", "pageNum": 1, "pageSize": limit},
                              user_id=user_id)
        return _records(data)

    async def search_posts(self, keyword: str, limit: int = 8, user_id: int = 0) -> List[dict]:
        """按关键词搜索社区动态，失败时返回空列表"""
        data = await self.get(settings.SPACE_SERVICE_NAME, "/space/page",
                              params={"keyword": keyword, "sort": "hot", "pageNum": 1, "pageSize": limit},
                              user_id=user_id)
        return _records(data)

    async def get_my_posts(self, user_id: int, limit: int = 10) -> List[dict]:
        """查询用户自己发布的动态，用于推断其关注的物种与品类；失败时返回空列表"""
        data = await self.get(settings.SPACE_SERVICE_NAME, "/space/page",
                              params={"userId": user_id, "pageNum": 1, "pageSize": limit},
                              user_id=user_id)
        return _records(data)


    async def search_products(self, keyword: str = "", limit: int = 12,
                              category: Optional[int] = None, user_id: int = 0) -> List[dict]:
        """按关键词 / 分类搜索在售商品，空关键词按默认排序取在售；失败时返回空列表"""
        params: dict = {"pageNum": 1, "pageSize": limit}
        # 空关键词不传参：部分下游会把空串当作「匹配空」而返回 0 条。
        if keyword:
            params["keyword"] = keyword
        if category is not None:
            params["category"] = category
        data = await self.get(settings.SHOP_SERVICE_NAME, "/shop/product/page",
                              params=params, user_id=user_id)
        return _records(data)

    async def get_my_cart(self, user_id: int) -> List[dict]:
        """查询用户购物车（含失效项及其原因），失败时返回空列表"""
        data = await self.get(settings.SHOP_SERVICE_NAME, "/shop/cart", user_id=user_id)
        return data if isinstance(data, list) else []

    async def get_my_orders(self, user_id: int, limit: int = 10) -> List[dict]:
        """查询用户最近订单，失败时返回空列表"""
        data = await self.get(settings.SHOP_SERVICE_NAME, "/shop/order/page",
                              params={"pageNum": 1, "pageSize": limit}, user_id=user_id)
        return _records(data)

    async def get_product_reviews(self, product_id: int, limit: int = 50) -> List[dict]:
        """查询指定商品的评价列表；公开数据不传 `user_id`，避免下游按用户裁剪可见性"""
        data = await self.get(settings.SHOP_SERVICE_NAME, "/shop/review/page",
                              params={"productId": product_id, "pageNum": 1, "pageSize": limit})
        return _records(data)

    async def get_my_reviews(self, user_id: int, limit: int = 10) -> List[dict]:
        """查询用户发表过的商品评价，用于推断其消费偏好；失败时返回空列表"""
        data = await self.get(settings.SHOP_SERVICE_NAME, "/shop/review/my/page",
                              params={"pageNum": 1, "pageSize": limit}, user_id=user_id)
        return _records(data)

    async def get_data_profile(self, user_id: int) -> Optional[dict]:
        """从数据中台读取用户画像与特征；失败降级为 None，调用方回退到本地推断"""
        data = await self.get(settings.DATA_SERVICE_NAME, f"/data/internal/profile/{user_id}",
                              user_id=user_id)
        return data if isinstance(data, dict) else None

    async def get_product_stats(self, product_ids: List[int], user_id: int = 0) -> List[dict]:
        """从数据中台批量读取商品 CTR / 热度统计，供推荐重排；失败降级为空列表"""
        if not product_ids:
            return []
        ids = ",".join(str(p) for p in product_ids if p is not None)
        data = await self.get(settings.DATA_SERVICE_NAME, "/data/internal/product-stats",
                              params={"ids": ids}, user_id=user_id)
        return data if isinstance(data, list) else []

    async def get_rerank_model(self, user_id: int = 0) -> Optional[dict]:
        """从数据中台读取当前激活的重排模型特征与权重，无模型或失败时返回 None"""
        data = await self.get(settings.DATA_SERVICE_NAME, "/data/internal/model", user_id=user_id)
        return data if isinstance(data, dict) else None


def _records(data: Any) -> List[dict]:
    """从分页响应中取出记录数组，兼容 `{"records": [...]}` 与直接返回数组两种形态。

    结构不符时返回空列表，不抛错。
    """
    if isinstance(data, dict):
        records = data.get("records")
        return records if isinstance(records, list) else []
    if isinstance(data, list):
        return data
    return []


# 进程级单例：所有业务接口共用同一个连接池。
biz = BizClient()

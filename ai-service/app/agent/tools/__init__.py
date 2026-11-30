"""自主 Agent 的工具子包：按业务域组织可插拔注册表，并区分只读能力与写操作。

只读分组：`knowledge` / `pet` / `shop` / `community` / `profile`；写操作 `cart` / `interaction` /
`pet_edit` / `publish` 默认开启（发布逐次审批），`content` 默认关闭；下单支付不提供工具，能力止于加购。
"""

from app.agent.tools.knowledge import search_pet_knowledge
from app.agent.tools.registry import (
    ALL_GROUPS,
    WRITE_GROUPS,
    ToolContext,
    build_tools,
    build_tools_async,
    enabled_groups,
    has_write_tools,
)

__all__ = [
    "ALL_GROUPS",
    "WRITE_GROUPS",
    "ToolContext",
    "build_tools",
    "build_tools_async",
    "enabled_groups",
    "has_write_tools",
    "search_pet_knowledge",
]

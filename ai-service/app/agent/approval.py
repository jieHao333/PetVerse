"""敏感操作的人工审批：工具产生副作用前挂起整张图，等用户在前端审批卡片确认。

`interrupt()` 抛控制流异常并由 checkpoint 保存现场，审批后路由层用 `Command(resume=...)` 重新进图，
被中断的节点会从头重跑，所以 `interrupt()` 之前不能有任何副作用；无 checkpointer 时工具一律拒绝执行。
"""

import logging
from dataclasses import dataclass
from typing import Any, Dict, List, Optional

from langgraph.types import interrupt

from app.config import settings

logger = logging.getLogger(__name__)

# 审批卡片里的条目：{"label": "应付金额", "value": "¥199.00"}
Summary = List[Dict[str, str]]


@dataclass(frozen=True)
class ApprovalOutcome:
    """一次审批的结果；`unavailable` 为 True 表示通道不可用，调用方必须拒绝执行而不能自动通过。"""

    required: bool
    approved: bool
    reason: str = ""
    unavailable: bool = False

    @property
    def blocked(self) -> bool:
        """是否应阻止本次操作。"""
        return self.required and not self.approved


def guarded_tools() -> set[str]:
    """读取配置中需要人工审批的工具名集合，集合为空表示无需审批。"""
    raw = (settings.AGENT_APPROVAL_TOOLS or "").strip()
    return {name.strip() for name in raw.split(",") if name.strip()}


def is_guarded(tool_name: str) -> bool:
    """判断某个工具是否需要人工审批。"""
    return tool_name in guarded_tools()


def request_approval(state: Dict[str, Any], tool_name: str, title: str,
                     summary: Summary, resource: Optional[Any] = None) -> ApprovalOutcome:
    """在工具内请求人工审批，需要审批时挂起整张图，批准后才继续。

    被拒或通道不可用时 `blocked=True`，调用方必须立即返回；恢复后节点会从头重跑到这里，调用点之前不能有副作用。
    """
    if not is_guarded(tool_name):
        return ApprovalOutcome(required=False, approved=True)

    if not state.get("approval_available"):
        # 没有 checkpointer 就存不了中断现场，恢复时无从继续——只能拒绝。
        logger.warning("审批通道不可用，拒绝执行敏感操作: tool=%s user=%s", tool_name, state.get("user_id"))
        return ApprovalOutcome(required=True, approved=False, unavailable=True)

    decision = interrupt({
        "type": "approval",
        "action": tool_name,
        "title": title,
        "summary": summary,
        "resource": resource,
    })

    # 恢复后 interrupt 直接返回审批结果；结构异常一律视为拒绝（失败关闭）。
    if isinstance(decision, dict) and decision.get("approved") is True:
        logger.info("人工审批通过: tool=%s user=%s", tool_name, state.get("user_id"))
        return ApprovalOutcome(required=True, approved=True)
    reason = ""
    if isinstance(decision, dict):
        reason = str(decision.get("reason") or "").strip()
    logger.info("人工审批拒绝: tool=%s user=%s reason=%s", tool_name, state.get("user_id"), reason)
    return ApprovalOutcome(required=True, approved=False, reason=reason)

"""自主 Agent 的状态定义：对话 AgentLoop 的图状态与初始状态工厂。

状态是一轮对话的唯一事实来源，由 checkpointer 按 `thread_id` 持久化；`messages` 沿用 `add_messages`
且字段名不变（改名或换 reducer 会让存量会话失忆），其余字段 `total=False`，`knowledge` 累积去重。
"""

from typing import Annotated, Any, Dict, List, TypedDict
from uuid import uuid4

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages


def merge_knowledge(left: List[dict], right: List[dict]) -> List[dict]:
    """合并两批引用来源，去重并保持先到先得顺序（即引用编号顺序）。

    普通通道是后写覆盖，引用来源却要累积：模型可能先查症状、再查护理，两次片段都要出现在引用面板里。
    """
    merged: List[dict] = []
    seen = set()
    for item in list(left or []) + list(right or []):
        if not isinstance(item, dict):
            continue
        # chunk_id 是知识库片段的稳定标识；缺失时退化为「文档 + 小节 + 内容前缀」三元组。
        key = item.get("chunk_id") or (
            item.get("doc_id"),
            item.get("section"),
            str(item.get("content") or "")[:64],
        )
        if key in seen:
            continue
        seen.add(key)
        merged.append(item)
    return merged


class AgentState(TypedDict, total=False):
    """对话 AgentLoop 的图状态。

    `messages` 沿用 `add_messages` 且不可改名（存量 checkpoint 只有这个通道）；`knowledge` 累积去重，
    `approval_available` 决定敏感工具挂起审批还是直接拒绝执行，不能降级为自动放行。
    """

    messages: Annotated[List[AnyMessage], add_messages]
    query: str
    run_id: str
    pet: Dict[str, Any]
    user_id: int
    attachments: List[Dict[str, Any]]
    system_prompt: str
    memory_text: str
    medical: bool
    approval_available: bool
    needs_evidence: bool
    step: int
    knowledge: Annotated[List[dict], merge_knowledge]
    reply: str
    vision: bool


def initial_state(query: str, pet: Dict[str, Any], user_id: int,
                  messages: List[AnyMessage],
                  attachments: List[Dict[str, Any]] | None = None) -> AgentState:
    """构造一轮对话的初始状态，显式列全字段以免各节点到处判空。

    `run_id` 每次生成；路由层「首帧前失败」会用同一个 state 重跑图，`run_id` 不变，写操作据此识别重复执行。
    """
    return {
        "query": query,
        "run_id": uuid4().hex,
        "pet": pet or {},
        "user_id": user_id,
        "attachments": attachments or [],
        "messages": messages or [],
        "system_prompt": "",
        "memory_text": "",
        "medical": False,
        "approval_available": False,
        "needs_evidence": False,
        "step": 0,
        "knowledge": [],
        "reply": "",
        "vision": False,
    }

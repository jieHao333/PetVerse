"""养宠顾问对话的自主 AgentLoop 运行时：可编译、可持久化、可流式消费的 LangGraph 应用。

接入层只需 `get_chat_agent()` 取图、`initial_state()` 构造输入，其余决策全部发生在图内；
`app/graph/` 那三张是步骤固定的确定性批处理图，对话链路因步骤数不定改由本包承载。
"""

from app.agent.graph import get_chat_agent, preview_knowledge
from app.agent.state import AgentState, initial_state

__all__ = ["AgentState", "get_chat_agent", "initial_state", "preview_knowledge"]

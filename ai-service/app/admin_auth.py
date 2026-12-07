"""管理端接口的身份校验，知识库 / AI 扩展管理共用。

`X-User-Role` 为主通道（网关先剥离客户端自带的 X-User-Id / X-User-Role 再按 JWT 重新注入），
`X-Kb-Admin` + `KB_ADMIN_TOKEN` 为不经网关直连本服务跑运维的备选通道——直连进程能伪造角色头，故仅用于该场景。
"""

from typing import Optional

from fastapi.responses import JSONResponse

from app.config import settings
from app.schemas import fail

ROLE_ADMIN = "ADMIN"

# user.role 自多角色改造后以逗号分隔存储（如 "ADMIN,MERCHANT"），判断时必须逐段比对
ROLE_SEPARATOR = ","


def has_role(raw: Optional[str], target: str) -> bool:
    """判断逗号分隔的角色串中是否包含目标角色。

    与后端 `UserRole.hasRole`、网关 `AuthGlobalFilter.hasRole` 保持同一语义：
    整串全等会让「管理员 + 商家」这类组合身份丢掉管理员权限（ADMIN,MERCHANT != ADMIN）。
    """
    if not raw or not target:
        return False
    wanted = target.strip().upper()
    if not wanted:
        return False
    return any(part.strip().upper() == wanted for part in raw.split(ROLE_SEPARATOR))


def parse_uid(raw: Optional[str]) -> Optional[int]:
    """解析请求头里的用户 ID，缺失或非法时返回 None。"""
    if not raw:
        return None
    try:
        user_id = int(raw)
    except (TypeError, ValueError):
        return None
    return user_id if user_id > 0 else None


def admin_denied(x_user_id: Optional[str], x_user_role: Optional[str],
                 x_kb_admin: Optional[str], resource: str) -> Optional[JSONResponse]:
    """管理员校验，两条通道任一通过即可：备选令牌（直连运维）或网关鉴权后的 ADMIN 角色。

    返回 None 表示通过，否则返回可直接下发的拒绝报文（401 未登录 / 403 无权限）；`resource` 用于拼接拒绝文案。
    """
    token = (settings.KB_ADMIN_TOKEN or "").strip()
    # 令牌必须非空才启用该通道，否则「配置为空 + 请求头为空」会直接放行所有人。
    if token and (x_kb_admin or "").strip() == token:
        return None
    if parse_uid(x_user_id) is None:
        return JSONResponse(status_code=200, content=fail(401, "未登录"))
    if has_role(x_user_role, ROLE_ADMIN):
        return None
    return JSONResponse(status_code=200, content=fail(403, f"仅管理员可管理{resource}"))
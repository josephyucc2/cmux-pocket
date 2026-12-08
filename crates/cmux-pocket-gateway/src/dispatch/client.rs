//! `mobile.client.visibility` and `diagnostics.stats`.

use serde_json::{json, Value};

use crate::dispatch::DispatchContext;
use crate::error::GatewayError;

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    method: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    if method == "diagnostics.stats" {
        let res = json!({"id": id_val, "result": ctx.session.stats().snapshot()});
        return ctx.session.send_json(res).await;
    }

    let Some(visible) = params.get("visible").and_then(|v| v.as_bool()) else {
        let res = json!({"id": id_val, "error": {
            "code": cmux_pocket_protocol::rpc::CODE_INVALID_PARAMS,
            "message": "visible (bool) is required",
        }});
        return ctx.session.send_json(res).await;
    };
    let chat_view = params.get("view").and_then(|v| v.as_str()) == Some("chat");

    let needs_refresh = ctx.session.set_visibility(visible, chat_view);
    ctx.session
        .send_json(json!({"id": id_val, "result": {"status": "ok"}}))
        .await?;

    if needs_refresh {
        ctx.session.reset_render_sig();
        if visible {
            if let Ok(workspaces) = ctx.backend.list_workspaces().await {
                let _ = ctx
                    .session
                    .send_json(json!({
                        "event": "workspace.tree",
                        "data": {"action": "sync", "workspaces": workspaces},
                    }))
                    .await;
            }
        }
        if let Some(sid) = ctx.session.active_surface_id() {
            ctx.callbacks.request_priority_refresh(sid);
        }
    }
    Ok(())
}

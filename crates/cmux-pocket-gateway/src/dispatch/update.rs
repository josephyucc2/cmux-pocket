//! `update.check` / `update.download` RPCs for the phone's in-app updater.

use cmux_pocket_protocol::rpc::CODE_INVALID_PARAMS;
use serde_json::{json, Value};

use crate::dispatch::DispatchContext;
use crate::error::GatewayError;
use crate::updates;

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    method: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    let dir = ctx.updates_dir.to_path_buf();
    let num = |key: &str| params.get(key).and_then(Value::as_u64);
    let (offset, length) = (num("offset"), num("length"));
    let download = method == "update.download";
    let result = tokio::task::spawn_blocking(move || {
        if download {
            updates::download(&dir, offset, length)
        } else {
            updates::check(&dir).map(|m| m.unwrap_or(Value::Null))
        }
    })
    .await
    .unwrap_or_else(|_| Err(updates::DENIED.to_string()));
    let frame = match result {
        Ok(value) => json!({"id": id_val, "result": value}),
        Err(message) => {
            json!({"id": id_val, "error": {"code": CODE_INVALID_PARAMS, "message": message}})
        }
    };
    ctx.session.send_json(frame).await
}

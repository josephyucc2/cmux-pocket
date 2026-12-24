//! `artifacts.list` / `artifacts.pin` RPCs (see crate::artifacts). File IO runs off the async runtime.

use cmux_pocket_protocol::rpc::{CODE_INTERNAL_ERROR, CODE_INVALID_PARAMS};
use serde_json::{json, Value};

use crate::artifacts::PinError;
use crate::dispatch::DispatchContext;
use crate::error::GatewayError;

pub(crate) async fn dispatch(
    ctx: &DispatchContext<'_>,
    id_val: &Value,
    method: &str,
    params: &Value,
) -> Result<(), GatewayError> {
    let (store, params, pin) = (ctx.artifacts.clone(), params.clone(), method == "artifacts.pin");
    let reply = tokio::task::spawn_blocking(move || {
        let text = |key: &str| params.get(key).and_then(Value::as_str);
        if !pin {
            return Ok(store.list(text("query").unwrap_or("")));
        }
        let Some(pinned) = params.get("pinned").and_then(Value::as_bool) else {
            return Err((CODE_INVALID_PARAMS, "pinned is required".to_string()));
        };
        match store.pin(text("url").unwrap_or(""), pinned, text("title")) {
            Ok(pins) => Ok(json!({"pins": pins})),
            Err(PinError::Invalid(m)) => Err((CODE_INVALID_PARAMS, m.to_string())),
            Err(PinError::Failed(m)) => Err((CODE_INTERNAL_ERROR, m)),
        }
    })
    .await
    .unwrap_or_else(|_| Err((CODE_INTERNAL_ERROR, "artifacts failed".to_string())));
    let frame = match reply {
        Ok(result) => json!({"id": id_val, "result": result}),
        Err((code, message)) => json!({"id": id_val, "error": {"code": code, "message": message}}),
    };
    ctx.session.send_json(frame).await
}

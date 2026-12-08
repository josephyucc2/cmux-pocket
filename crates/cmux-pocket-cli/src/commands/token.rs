//! Implementation of `cmux-pocket token` subcommands.

use crate::cli::TokenSubcommand;
use crate::error::CliError;
use crate::output::{print_success, token_fingerprint};
use cmux_pocket_macos::{
    get_current_uid, launchctl_kickstart_cmd, load_config, load_token, rotate_token, GatewayConfig,
    CommandSpec, LaunchdTarget, PocketPaths, DEFAULT_LAUNCHD_LABEL,
};
use serde::Serialize;
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Serialize)]
pub struct TokenPathData {
    pub path: String,
}

#[derive(Debug, Serialize)]
pub struct TokenShowData {
    pub path: String,
    pub exists: bool,
    pub fingerprint: String,
    pub length: usize,
    pub permissions_valid: bool,
}

#[derive(Debug, Serialize)]
pub struct TokenRotateData {
    pub path: String,
    pub new_fingerprint: String,
    pub service_reloaded: bool,
    pub note: String,
}

/// Token file read by the installed LaunchAgent, or `None` when it cannot be determined.
fn service_token_path(service_paths: &PocketPaths) -> Option<PathBuf> {
    // Index 4 is the `--config` value written by `generate_launchd_plist`.
    let out = CommandSpec::new("/usr/bin/plutil")
        .args(["-extract", "ProgramArguments.4", "raw", "-o", "-"])
        .arg(service_paths.plist_file.to_string_lossy())
        .to_std_command()
        .output()
        .ok()
        .filter(|out| out.status.success())?;
    let config_file = PathBuf::from(String::from_utf8(out.stdout).ok()?.trim_end_matches('\n'));
    let config = load_config(&config_file).ok()?;
    config
        .resolve_token_path(&service_paths.with_custom_config(&config_file))
        .canonicalize()
        .ok()
}

/// Restarts the LaunchAgent through `run` only if it reads `token_path`; returns whether it restarted.
pub fn reload_service_using_token(
    service_paths: &PocketPaths,
    token_path: &Path,
    run: impl FnOnce(&CommandSpec) -> bool,
) -> bool {
    let uses_token = service_token_path(service_paths)
        .is_some_and(|used| token_path.canonicalize().is_ok_and(|rotated| rotated == used));
    uses_token
        && run(&launchctl_kickstart_cmd(
            &LaunchdTarget::Gui(get_current_uid()),
            DEFAULT_LAUNCHD_LABEL,
            true,
        ))
}

/// Handles `cmux-pocket token` subcommands.
pub async fn handle_token(
    paths: &PocketPaths,
    subcmd: &TokenSubcommand,
    json_mode: bool,
) -> Result<(), CliError> {
    let config = if paths.config_file.exists() {
        load_config(&paths.config_file).unwrap_or_default()
    } else {
        GatewayConfig::default()
    };
    let token_path = config.resolve_token_path(paths);

    match subcmd {
        TokenSubcommand::Path => {
            let path_str = token_path.display().to_string();
            let data = TokenPathData {
                path: path_str.clone(),
            };
            print_success(&data, &path_str, json_mode);
            Ok(())
        }
        TokenSubcommand::Show => {
            if !token_path.exists() {
                return Err(CliError::ConfigOrToken(format!(
                    "Token file does not exist at {}. Run 'cmux-pocket setup' to create one.",
                    token_path.display()
                )));
            }

            let token = load_token(&token_path)?;
            let fp = token_fingerprint(&token);
            let metadata = fs::metadata(&token_path)?;
            #[cfg(unix)]
            let mode = {
                use std::os::unix::fs::PermissionsExt;
                metadata.permissions().mode() & 0o777
            };
            #[cfg(not(unix))]
            let mode = 0o600;

            let permissions_valid = mode & 0o077 == 0;

            let data = TokenShowData {
                path: token_path.display().to_string(),
                exists: true,
                fingerprint: fp.clone(),
                length: token.trim().len(),
                permissions_valid,
            };

            let prose = format!(
                "Token path: {}\nFingerprint: {}\nPermissions: {:04o} (valid: {})\n(Raw secret is redacted and never printed)",
                token_path.display(),
                fp,
                mode,
                permissions_valid
            );

            print_success(&data, &prose, json_mode);
            Ok(())
        }
        TokenSubcommand::Rotate => {
            if let Some(parent) = token_path.parent() {
                cmux_pocket_macos::create_dir_user_only(parent)?;
            }

            let new_token = rotate_token(&token_path)?;
            let new_fp = token_fingerprint(&new_token);

            // The label is per user, not per config: only restart the service that reads this token.
            let service_reloaded = PocketPaths::discover().is_ok_and(|service_paths| {
                reload_service_using_token(&service_paths, &token_path, |cmd| {
                    cmd.to_std_command().status().is_ok_and(|s| s.success())
                })
            });

            let note = "Token rotated successfully. IMPORTANT: You MUST update your Android cmux Pocket connection profile with the new token.".to_string();

            let data = TokenRotateData {
                path: token_path.display().to_string(),
                new_fingerprint: new_fp.clone(),
                service_reloaded,
                note: note.clone(),
            };

            let prose = format!(
                "Token rotated successfully.\nNew fingerprint: {}\nPath: {}\nService reloaded: {}\n\nIMPORTANT: You MUST update your Android cmux Pocket connection profile with the new token.",
                new_fp,
                token_path.display(),
                service_reloaded
            );

            print_success(&data, &prose, json_mode);
            Ok(())
        }
    }
}

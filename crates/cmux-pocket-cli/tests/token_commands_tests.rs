use cmux_pocket_cli::cli::TokenSubcommand;
use cmux_pocket_cli::commands::handle_token;
use cmux_pocket_cli::commands::token::reload_service_using_token;
use cmux_pocket_cli::output::token_fingerprint;
use cmux_pocket_macos::{
    create_dir_user_only, generate_launchd_plist, launchctl_kickstart_cmd, load_token, save_config,
    save_launchd_plist, save_token, GatewayConfig, LaunchdPlistConfig, LaunchdTarget, PocketPaths,
};
use tempfile::TempDir;

/// Must run before every in-process rotate: keeps the user's live gateway out of reach.
fn block_launchd() {
    std::env::set_var("CMUX_POCKET_NO_LAUNCHD", "1");
}

#[tokio::test]
async fn test_token_show_and_rotate() {
    block_launchd();
    let temp = TempDir::new().unwrap();
    let paths = PocketPaths::from_home_dir(temp.path());

    create_dir_user_only(&paths.config_dir).unwrap();

    let initial_token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    save_token(&paths.token_file, initial_token).unwrap();

    let fp_initial = token_fingerprint(initial_token);

    // 1. Token show
    let show_res = handle_token(&paths, &TokenSubcommand::Show, false).await;
    assert!(show_res.is_ok());

    // 2. Token rotate
    let rotate_res = handle_token(&paths, &TokenSubcommand::Rotate, false).await;
    assert!(rotate_res.is_ok());

    // Verify token was changed
    let rotated_token = load_token(&paths.token_file).unwrap();
    assert_ne!(initial_token, rotated_token);
    assert_eq!(rotated_token.trim().len(), 64);

    let fp_rotated = token_fingerprint(&rotated_token);
    assert_ne!(fp_initial, fp_rotated);
}

#[tokio::test]
async fn test_token_show_missing_fails() {
    let temp = TempDir::new().unwrap();
    let paths = PocketPaths::from_home_dir(temp.path());

    let show_res = handle_token(&paths, &TokenSubcommand::Show, false).await;
    assert!(
        show_res.is_err(),
        "Token show on non-existent token should fail with error"
    );
}

#[test]
fn only_the_token_used_by_the_service_triggers_launchctl() {
    const TOKEN: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    let temp = TempDir::new().unwrap();
    let service = PocketPaths::from_home_dir(&temp.path().join("service"));
    let other = PocketPaths::from_home_dir(&temp.path().join("other"));
    for paths in [&service, &other] {
        create_dir_user_only(&paths.config_dir).unwrap();
        save_token(&paths.token_file, TOKEN).unwrap();
    }
    let reload = |token: &std::path::Path| {
        let mut commands = Vec::new();
        let reloaded = reload_service_using_token(&service, token, |cmd| {
            commands.push(cmd.to_argv());
            true
        });
        (reloaded, commands.len())
    };

    // No LaunchAgent installed: nothing to restart.
    assert_eq!(reload(&service.token_file), (false, 0));

    // The service runs with a custom config, so its token sits beside that config.
    let custom = service.with_custom_config(&temp.path().join("a & b/config.toml"));
    create_dir_user_only(&custom.config_dir).unwrap();
    save_config(&custom.config_file, &GatewayConfig::default()).unwrap();
    save_token(&custom.token_file, TOKEN).unwrap();
    create_dir_user_only(&service.launch_agents_dir).unwrap();
    let plist = LaunchdPlistConfig::new("/bin/echo", &custom.config_file, &service.log_dir);
    save_launchd_plist(&service.plist_file, &generate_launchd_plist(&plist).unwrap()).unwrap();

    assert_eq!(reload(&other.token_file), (false, 0));
    assert_eq!(reload(&service.token_file), (false, 0));
    assert_eq!(reload(&custom.token_file), (true, 1));
}

#[test]
fn no_launchd_variable_replaces_launchctl() {
    block_launchd();
    let cmd = launchctl_kickstart_cmd(&LaunchdTarget::Gui(0), "test.invalid", true);
    assert_ne!(cmd.to_std_command().get_program(), "launchctl");
}

//! Keeps Zed's own auto-updater off for the Zed the gateway runs.
//!
//! Stock Zed downloads a new stock release into `~/.local/zed.app` by itself. That replaces
//! the patched build: the bridge disappears, and the gateway even restarts into the stock app
//! because the running binary no longer matches the one on disk. Releases of the patched Zed
//! come only through `zed-zlink-update` and the gateway, so Zed's updater is switched off in
//! two places:
//!
//! * `"auto_update": false` in Zed's `settings.json`. A running Zed reloads the file and stops
//!   polling at once. The file may hold comments (JSONC), so only that one value is edited in
//!   the text.
//! * `ZED_UPDATE_EXPLANATION` in a drop-in for the Zed unit. With it set Zed never polls,
//!   whatever the settings say, and "Check for Updates" only shows the explanation. It takes
//!   effect on the next start of the unit.
//!
//! Both are checked when the gateway starts and before every start of the unit, so each
//! install or restart of the patched Zed runs without the updater. Failures are reported and
//! never block a start.

use super::*;
use tokio::process::Command;

const EXPLANATION: &str = "Zed is updated by the ZLink gateway (zed-zlink-update).";
const DROP_IN_NAME: &str = "50-zlink-no-auto-update.conf";

fn config_home() -> Option<PathBuf> {
    std::env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".config")))
}

fn settings_path() -> Option<PathBuf> {
    std::env::var_os("ZEDLINK_ZED_SETTINGS")
        .map(PathBuf::from)
        .or_else(|| config_home().map(|config| config.join("zed/settings.json")))
}

fn drop_in_path(unit: &str) -> Option<PathBuf> {
    config_home().map(|config| {
        config
            .join("systemd/user")
            .join(format!("{unit}.d"))
            .join(DROP_IN_NAME)
    })
}

fn drop_in_text() -> String {
    format!(
        "# Written by the ZLink gateway: the patched Zed is updated only by zed-zlink-update.\n\
         [Service]\n\
         Environment=\"ZED_UPDATE_EXPLANATION={EXPLANATION}\"\n"
    )
}

/// Skips whitespace and `//` / `/* */` comments from `index`.
fn skip_trivia(bytes: &[u8], mut index: usize) -> usize {
    loop {
        while index < bytes.len() && bytes[index].is_ascii_whitespace() {
            index += 1;
        }
        if bytes[index..].starts_with(b"//") {
            while index < bytes.len() && bytes[index] != b'\n' {
                index += 1;
            }
        } else if bytes[index..].starts_with(b"/*") {
            index += 2;
            while index < bytes.len() && !bytes[index..].starts_with(b"*/") {
                index += 1;
            }
            index = (index + 2).min(bytes.len());
        } else {
            return index;
        }
    }
}

/// End of the string literal that starts at `index` (just past the closing quote).
fn string_end(bytes: &[u8], mut index: usize) -> Option<usize> {
    index += 1;
    while index < bytes.len() {
        match bytes[index] {
            b'\\' => index += 2,
            b'"' => return Some(index + 1),
            _ => index += 1,
        }
    }
    None
}

/// End of the value that starts at `index`: a string, an object or array, or a bare word.
fn value_end(bytes: &[u8], index: usize) -> Option<usize> {
    match bytes.get(index)? {
        b'"' => string_end(bytes, index),
        b'{' | b'[' => {
            let mut depth = 0usize;
            let mut position = index;
            while position < bytes.len() {
                position = skip_trivia(bytes, position);
                match bytes.get(position)? {
                    b'"' => {
                        position = string_end(bytes, position)?;
                        continue;
                    }
                    b'{' | b'[' => depth += 1,
                    b'}' | b']' => {
                        depth -= 1;
                        if depth == 0 {
                            return Some(position + 1);
                        }
                    }
                    _ => {}
                }
                position += 1;
            }
            None
        }
        _ => {
            let mut position = index;
            while position < bytes.len()
                && !matches!(bytes[position], b',' | b'}' | b']' | b'/')
                && !bytes[position].is_ascii_whitespace()
            {
                position += 1;
            }
            (position > index).then_some(position)
        }
    }
}

/// `settings.json` text with `"auto_update": false` at the top level, or `None` when it is
/// already so or the text is not a JSON(C) object that can be edited safely.
pub(super) fn settings_without_auto_update(text: &str) -> Option<String> {
    let bytes = text.as_bytes();
    if text.trim().is_empty() {
        return Some("{\n  \"auto_update\": false\n}\n".to_owned());
    }
    let open = skip_trivia(bytes, 0);
    if bytes.get(open) != Some(&b'{') {
        return None;
    }
    let mut position = open + 1;
    loop {
        position = skip_trivia(bytes, position);
        match bytes.get(position)? {
            b'}' => break,
            b',' => {
                position += 1;
                continue;
            }
            b'"' => {}
            _ => return None,
        }
        let key_end = string_end(bytes, position)?;
        let key = &text[position + 1..key_end - 1];
        let colon = skip_trivia(bytes, key_end);
        if bytes.get(colon) != Some(&b':') {
            return None;
        }
        let value_start = skip_trivia(bytes, colon + 1);
        let end = value_end(bytes, value_start)?;
        if key == "auto_update" {
            if &text[value_start..end] == "false" {
                return None;
            }
            return Some(format!("{}false{}", &text[..value_start], &text[end..]));
        }
        position = end;
    }
    // No such key: add it first, so no trailing comma of the last entry matters.
    let after_open = skip_trivia(bytes, open + 1);
    let separator = if bytes.get(after_open) == Some(&b'}') {
        ""
    } else {
        ","
    };
    Some(format!(
        "{}\n  \"auto_update\": false{separator}{}",
        &text[..=open],
        &text[open + 1..]
    ))
}

/// Writes next to the real file (a symlinked dotfile stays a symlink) and renames over it.
fn replace_file(path: &Path, contents: &str) -> Result<()> {
    let target = fs::canonicalize(path).unwrap_or_else(|_| path.to_owned());
    if let Some(parent) = target.parent() {
        fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
    }
    let temporary = target.with_file_name(format!(
        ".{}.zlink-tmp",
        target
            .file_name()
            .and_then(|name| name.to_str())
            .unwrap_or("settings")
    ));
    fs::write(&temporary, contents).with_context(|| format!("write {}", temporary.display()))?;
    if let Ok(metadata) = fs::metadata(&target) {
        fs::set_permissions(&temporary, metadata.permissions()).ok();
    }
    fs::rename(&temporary, &target).with_context(|| format!("replace {}", target.display()))
}

/// Returns whether the file was changed.
fn disable_in_settings(path: &Path) -> Result<bool> {
    let text = match fs::read_to_string(path) {
        Ok(text) => text,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => String::new(),
        Err(error) => return Err(error).with_context(|| format!("read {}", path.display())),
    };
    let Some(updated) = settings_without_auto_update(&text) else {
        if !text.contains("\"auto_update\"") {
            bail!(
                "{} is not a JSON object the gateway can edit; set \"auto_update\": false by hand",
                path.display()
            );
        }
        return Ok(false);
    };
    replace_file(path, &updated)?;
    Ok(true)
}

/// Returns whether the drop-in was written (systemd then needs a daemon-reload).
fn write_drop_in(path: &Path) -> Result<bool> {
    let text = drop_in_text();
    if fs::read_to_string(path).is_ok_and(|current| current == text) {
        return Ok(false);
    }
    replace_file(path, &text)?;
    Ok(true)
}

async fn daemon_reload() -> Result<()> {
    let status = tokio::time::timeout(
        Duration::from_secs(30),
        Command::new("systemctl")
            .args(["--user", "daemon-reload"])
            .status(),
    )
    .await??;
    if !status.success() {
        bail!("systemctl --user daemon-reload failed");
    }
    Ok(())
}

/// Turns Zed's own updater off for `unit`. Never fails: problems are only reported.
pub(super) async fn keep_zed_auto_update_off(unit: &str) {
    if let Some(path) = settings_path() {
        match tokio::task::spawn_blocking({
            let path = path.clone();
            move || disable_in_settings(&path)
        })
        .await
        {
            Ok(Ok(true)) => eprintln!(
                "zed control: set \"auto_update\": false in {}",
                path.display()
            ),
            Ok(Ok(false)) => {}
            Ok(Err(error)) => crate::report!("zed auto-update: {error:#}"),
            Err(error) => crate::report!("zed auto-update: {error:#}"),
        }
    }
    let Some(path) = drop_in_path(unit) else {
        return;
    };
    match tokio::task::spawn_blocking({
        let path = path.clone();
        move || write_drop_in(&path)
    })
    .await
    {
        Ok(Ok(true)) => {
            eprintln!("zed control: wrote {}", path.display());
            if let Err(error) = daemon_reload().await {
                crate::report!("zed auto-update: {error:#}");
            }
        }
        Ok(Ok(false)) => {}
        Ok(Err(error)) => crate::report!("zed auto-update: {error:#}"),
        Err(error) => crate::report!("zed auto-update: {error:#}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parsed(text: &str) -> Value {
        serde_json::from_str(text).unwrap()
    }

    #[test]
    fn missing_or_empty_settings_get_the_key() {
        let text = settings_without_auto_update("").unwrap();
        assert_eq!(parsed(&text), json!({ "auto_update": false }));
        let text = settings_without_auto_update("{}").unwrap();
        assert_eq!(parsed(&text), json!({ "auto_update": false }));
        let text = settings_without_auto_update("  {\n}\n").unwrap();
        assert_eq!(parsed(&text), json!({ "auto_update": false }));
    }

    #[test]
    fn key_is_added_to_existing_settings() {
        let text = settings_without_auto_update("{\n  \"theme\": \"One Dark\",\n}\n").unwrap();
        assert!(text.contains("\"auto_update\": false,"));
        assert!(text.contains("\"theme\": \"One Dark\","));
    }

    #[test]
    fn true_is_switched_off_and_comments_stay() {
        let original = "// Zed settings\n{\n  // keep me\n  \"agent\": { \"auto_update\": true, \"x\": [1, {\"y\": \"}\"}] },\n  \"auto_update\" : true, /* c */\n  \"vim_mode\": true\n}\n";
        let text = settings_without_auto_update(original).unwrap();
        assert_eq!(
            text,
            original.replace("\"auto_update\" : true", "\"auto_update\" : false")
        );
    }

    #[test]
    fn false_is_left_alone() {
        assert_eq!(
            settings_without_auto_update("{ \"auto_update\": false }"),
            None
        );
    }

    #[test]
    fn strings_with_quotes_and_slashes_are_skipped() {
        let original = "{ \"a\": \"x\\\"// \\\\\", \"b\": \"/* }\", \"auto_update\": true }";
        let text = settings_without_auto_update(original).unwrap();
        assert!(text.ends_with("\"auto_update\": false }"));
    }

    #[test]
    fn non_objects_are_not_touched() {
        assert_eq!(settings_without_auto_update("[1, 2]"), None);
        assert_eq!(settings_without_auto_update("{ \"a\": "), None);
    }

    #[test]
    fn settings_file_is_written_through_a_symlink() {
        let directory = std::env::temp_dir().join(format!("zlink-auto-update-{}", Uuid::new_v4()));
        fs::create_dir_all(&directory).unwrap();
        let real = directory.join("real.json");
        let link = directory.join("settings.json");
        fs::write(&real, "{ \"theme\": \"x\" }").unwrap();
        std::os::unix::fs::symlink(&real, &link).unwrap();
        assert!(disable_in_settings(&link).unwrap());
        assert!(!disable_in_settings(&link).unwrap());
        assert!(
            fs::symlink_metadata(&link)
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert_eq!(
            parsed(&fs::read_to_string(&real).unwrap())["auto_update"],
            json!(false)
        );
        let drop_in = directory.join("zed.service.d").join(DROP_IN_NAME);
        assert!(write_drop_in(&drop_in).unwrap());
        assert!(!write_drop_in(&drop_in).unwrap());
        fs::remove_dir_all(&directory).ok();
    }
}

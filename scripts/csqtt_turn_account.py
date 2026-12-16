"""VK Teams for CSQTT: TURN from the Rawline bridge instead of a VK call.

The bridge (qwdtt/csqtt_bridge.go) serves TURN on loopback, as it does for WDTT Plus, and names it in
RAWLINE_TURN_ACCOUNT_URL and RAWLINE_TURN_ACCOUNT_KEY. Without them the client runs exactly as before.
The same patch applies to CSQTT Legacy 2.5.0, Compat 2.1.9 and CSQTTR: their get_credentials is the same.
"""
from pathlib import Path

ENTRY = "    pub async fn get_credentials(&self, link: &str, stream_id: usize) -> Result<TurnCredentials> {\n"

FUNCTIONS = r'''

// Rawline: TURN from the bridge's loopback server (VK Teams). None when the bridge serves none.
async fn rawline_turn_account(stream_id: usize) -> Option<Result<TurnCredentials>> {
    let url = std::env::var("RAWLINE_TURN_ACCOUNT_URL").ok().filter(|value| !value.is_empty())?;
    let key = std::env::var("RAWLINE_TURN_ACCOUNT_KEY").ok()?;
    // One call per credential set, as Auto JS numbers them (credential_stream_id = id * 100).
    let group = stream_id / 100;
    // A worker asks for a set again only when its TURN was used up or refused (486 and the like): then the
    // helper must drop that lease and its call, or it would hand back the same refused credentials.
    static ASKED: std::sync::OnceLock<std::sync::Mutex<std::collections::HashSet<usize>>> = std::sync::OnceLock::new();
    let refresh = !ASKED.get_or_init(Default::default).lock().map(|mut asked| asked.insert(group)).unwrap_or(true);
    Some(rawline_turn_lease(&url, &key, group, refresh).await)
}

async fn rawline_turn_lease(url: &str, key: &str, group: usize, refresh: bool) -> Result<TurnCredentials> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let address = url.strip_prefix("http://").and_then(|rest| rest.split_once('/'));
    let (host, path) = address.ok_or_else(|| anyhow::anyhow!("VK Teams: invalid TURN helper address"))?;
    let exchange = async {
        let mut stream = tokio::net::TcpStream::connect(host).await?;
        let refresh = if refresh { "&refresh=1" } else { "" };
        let request = format!("GET /{path}?group={group}{refresh} HTTP/1.0\r\nHost: {host}\r\nAuthorization: Bearer {key}\r\n\r\n");
        stream.write_all(request.as_bytes()).await?;
        let mut response = Vec::new();
        stream.take(1 << 20).read_to_end(&mut response).await?;
        anyhow::Ok(response)
    };
    let response = tokio::time::timeout(std::time::Duration::from_secs(90), exchange)
        .await
        .map_err(|_| anyhow::anyhow!("VK Teams: the TURN helper did not answer"))??;
    let text = String::from_utf8_lossy(&response);
    let (head, body) = text.split_once("\r\n\r\n").ok_or_else(|| anyhow::anyhow!("VK Teams: invalid TURN helper answer"))?;
    if head.split_whitespace().nth(1) != Some("200") {
        anyhow::bail!("VK Teams: {}", body.trim());
    }
    let lease: serde_json::Value = serde_json::from_str(body)?;
    parse_turn_credentials(&serde_json::json!({
        "turn_server": {"username": lease["u"], "credential": lease["p"], "urls": lease["urls"]}
    }))
}
'''


def apply(root: Path) -> None:
    auth = root / "rust-client/auth.rs"
    source = auth.read_text(encoding="utf-8")
    if "rawline_turn_account" in source:
        return
    assert source.count(ENTRY) == 1, "CSQTT get_credentials changed"
    source = source.replace(ENTRY, ENTRY + "        if let Some(credentials) = rawline_turn_account(stream_id).await {\n"
                            "            return credentials;\n        }\n", 1)
    auth.write_text(source + FUNCTIONS, encoding="utf-8", newline="\n")

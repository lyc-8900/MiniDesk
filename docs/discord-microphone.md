# Discord 麥克風狀態設定

此功能使用 Discord Bot 的標準 Gateway 語音狀態事件。適用於 Bot 與你同在的伺服器語音頻道。私人 DM 通話無法取得。Bot 不需要加入語音、不錄音，也不需要 Administrator 或特權 Intents。

## 設定

1. 在 Discord Developer Portal 開啟你的 MiniDesk 應用程式，在 Bot 頁確認 Bot 存在並取得 Bot Token。Token 是密碼，請勿貼到聊天或 GitHub。若已有其他程式使用此 Token，請勿重設，另建專用 Bot。
2. 在 Installation / OAuth2 URL Generator 設定 bot 安裝範圍，邀請 Bot 到你使用的伺服器。需要管理伺服器權限。只授予查看相關頻道的權限，確認 Bot 能看見該語音頻道。
3. Discord 使用者設定 → 進階 → 開發者模式。右鍵伺服器圖示複製伺服器 ID，右鍵自己的帳號複製使用者 ID。
4. 在執行 MiniDesk 電腦端的同一個 Python 環境安裝 `python -m pip install "discord.py>=2.4,<3"`。
5. 在 Windows 使用者目錄下建立 `.minidesk/discord.json`，以 UTF-8 儲存以下內容，填入你的資料。請勿提交此檔案或分享 Token。

```json
{
  "bot_token": "在本機填入 Bot Token",
  "guild_id": "伺服器 ID",
  "user_id": "自己的使用者 ID"
}
```

6. 重新啟動 MiniDesk 電腦端。手機連線後，頂部會顯示伺服器回報的開關狀態。若 Bot 連線失敗或頻道不可見，狀態會顯示未知或未在可見頻道。
7. 在 Discord 桌面版的使用者設定 → 快捷鍵，設定「切換靜音」為 Ctrl+Shift+M。手機頂部的切換按鈕透過電腦送出此快捷鍵。請先測試 Discord 與遊戲同時執行時快捷鍵是否生效。伺服器管理員靜音無法由此按鈕解除。

設定檔含有 Bot Token，請限制其他 Windows 使用者存取。刪除設定檔並重新啟動可停用觀察功能。Bot 會透過 Discord 接收伺服器語音狀態，MiniDesk 僅將設定使用者的狀態回傳給已通過 PIN 驗證的手機。網路請使用可信任的區網或 Tailscale。

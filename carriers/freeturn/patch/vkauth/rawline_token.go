package vkauth

// UseWebToken starts the account from Rawline's account lab: VK is bound there through the OAuth
// window of client 6287487, as MRTT binds it, and that token is what login.vk.ru's web_token gives.
// No browser cookies are kept, so the session check gets a placeholder; a stale token ends in
// ErrSessionExpired, and the app binds the account again.
func (a *Account) UseWebToken(token string) {
	a.fetchMu.Lock()
	defer a.fetchMu.Unlock()
	a.stateMu.Lock()
	a.cookies.setAll("rawline_oauth=1")
	a.stateMu.Unlock()
	a.syncSessionGen()
	a.webToken = token
	a.okAuthToken, a.okSessionKey = "", ""
}

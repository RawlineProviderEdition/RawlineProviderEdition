package vk

// UseWebToken: see vkauth.Account.UseWebToken.
func (a *Account) UseWebToken(token string) { a.inner.UseWebToken(token) }

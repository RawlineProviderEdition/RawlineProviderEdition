// Rawline: what the vkcalls engine does differently in a VK Teams call. The
// build copies this file into internal/engine/vkcalls (see hook.py).
package vkcalls

import "net/url"

// rawlineMediaSettings is the media state a session announces. A VK Teams
// call (clientType VK_TEAMS, set by the vkteams provider) rejects the
// animoji, fast screen sharing and audio sharing flags of the VK client, so
// it gets only the three it accepts, all off as for VK.
func rawlineMediaSettings(endpoint string) map[string]any {
	if u, err := url.Parse(endpoint); err == nil && u.Query().Get("clientType") == "VK_TEAMS" {
		return map[string]any{"isAudioEnabled": false, "isVideoEnabled": false, "isScreenSharingEnabled": false}
	}
	return map[string]any{"isAudioEnabled": false, "isVideoEnabled": false,
		"isScreenSharingEnabled": false, "isFastScreenSharingEnabled": false,
		"isAudioSharingEnabled": false, "isAnimojiEnabled": true}
}

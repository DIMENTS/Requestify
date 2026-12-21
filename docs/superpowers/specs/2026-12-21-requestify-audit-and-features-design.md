# Requestify 0.4.0: a full audit, and seven features

Date: 2026-12-21. The user asked for a full audit, bug fixes and features that make the app better, and chose the
features from a list on 2026-12-21: OBS overlay, last round, smarter commands, a ping when your song starts,
`!voteskip`, repairing the queue, and tray actions. Not chosen (and not built): global hotkeys, backup, fair turns and
role perks, a summary after the stream.

## Global constraints

- **No extra Spotify polling.** Every feature follows what the polls already know (see the call budget of 2026-11-25).
- **No new Twitch scopes**, so nobody has to log in again.
- **Saved formats:** new fields always have a default; existing names never change; each new field is pinned in
  `SavedFormatCompatTest`. `RejectReason` gets no new value: an older version would set rejected.json aside.
- **Strings:** every string in both `strings.xml` files, with the same keys. Dutch says "Kanaalpunten", never "Channel
  Points", and "verzoek", never "request".
- **Off or harmless by default.** Existing users notice nothing until they use it.
- Test-first; the layout guard and the motion tests stay green.

## Last round ("Laatste ronde")

**Problem.** Closing does two things at once: no new requests, and nothing more goes to Spotify. Viewers who wait never
hear their song, and it is cleared after the stream.

**Behaviour.** A third state between open and closed: no new free requests, but the queue plays on.

| | Open | Last round | Closed |
|---|---|---|---|
| Free requests (`!sr`, Kanaalpunten) | in | rejected; chat says it is the last round | rejected |
| Channel Points reward | on | paused | paused |
| Paid requests | in | in, and they play | in, they wait |
| Queue goes to Spotify | yes | yes | no |

- It is a close by hand (`override = false`) plus `StreamState.lastRound = true`, so an older version reads it as closed.
- It ends like every choice by hand: at the real end of the stream, when the stream goes live again, or when somebody
  opens or closes. Offline nothing plays at once; a drop within the grace resumes the last round.
- Started while offline (after opening by hand), it stays until opened, closed or live, and it does not clear the queue:
  the postponed clear waits for a real close.
- It does not end when the queue is empty: a paid request that comes in later still plays.
- An unconfirmed "live" after a restart: nothing plays until Twitch confirms, as with open.
- Installing an update counts it as busy, and Spotify is followed as while open.
- `RejectReason.Closed` stays the saved reason; only the chat text differs.

**API.** `RequestsMode { Open, LastRound, Closed }`; `RequestsGate.setMode(mode, by: String? = null)`;
`RequestsGate.playing: StateFlow<Boolean>` (open or last round) for `PlaybackController`; `open` keeps meaning "takes
requests"; `GateStatus.mode`. The Log names who did it when it was a moderator.

**App.** The title-bar button keeps working as it does (one click opens or closes); beside it a small arrow opens a menu
with the three states.

**Chat.** `!requests open | last | close` (name configurable; Dutch `laatste` and `dicht` work too; without a word it says
how it stands). Moderators only while the stream is live, so nobody starts the queue on the streamer's private listening;
the broadcaster always. Anyone else is ignored without a word.

## Smarter commands

- **`!queue` says how long:** "Jij staat op #3 (≈ 12 min)". A request already with Spotify: "Jouw nummer is het volgende".
  No time while nothing goes to Spotify or it is paused: it would be wrong. One calculation, shared with `!sr`'s answer.
- **`!blacklist 3`** blocks the song at that `!queue` position and takes it out; **`!blacklist @viewer`** blocks that viewer;
  without anything it blocks what plays, as now. Any other text blocks nothing and explains the command (it used to block
  whatever played, perhaps a song somebody paid for). The broadcaster cannot be blocked. The reply names what was blocked.
- **Fewer calls for `!sr`:** what needs no song is checked first (blocked viewer, closed, queue full, viewer limit,
  cooldown), so a refused free request costs no Spotify call. It is all checked again when the request is added. Lookups are
  remembered for 30 minutes (200 at most). A viewer whose last 4 lookups within a minute gave no accepted request is
  answered once and then ignored for a minute. Paid requests are never limited or checked early, and redemptions are always
  answered and refunded. A row in Rejected without a song keeps "Toch toevoegen": it looks the song up then.

## Your song is on

"Kijkers een seintje geven als hun nummer begint", off by default: "@naam, je nummer speelt nu: X – Y". Only for viewers with
a Twitch id, only when the request waited 5 minutes or more, once per request, and only while it really plays (not for one
that turns out to have played while Requestify was closed).

## !voteskip

Off by default, with "Stemmen nodig" (2 to 50, default 5). The same viewers as `!sr`. One vote per viewer per request; votes
go when the song changes. Only free viewer requests can be voted away: never a paid one, the streamer's own music or an own
add. Chat hears the count at the first vote and the result, nothing in between. It skips like `!skip`, only while that song
still plays. Twitch cannot refund a redemption that started playing; the setting says so.

This replaces the v1 non-goal "Viewer voting": the user chose it on 2026-12-21.

## Repairing the queue

- **Undo a removal:** a snackbar "Verwijderd: X" with "Ongedaan maken" puts the request back where it was. The same for a
  row taken out of Rejected.
- **"Als volgende"** in a row's menu moves it to the front. A request already with Spotify still goes first.
- **"Terug in de wachtrij"** in a played row's menu puts it at the front again, with its requester, source and paid mark.
- Points were refunded at the removal, so a request that comes back never refers to its redemption again (new id, no
  `sourceRef`), as with "Toch toevoegen".

## Tray actions

Between the status line and Open: what plays (a disabled line, cut off when long), Skip, Pause or Play, and Open, Last
round or Close requests. What makes no sense now is greyed out. The menu changes only when something it shows changes.

## OBS overlay

**Behaviour.** Settings → "Overlay voor OBS", off by default: a local page for an OBS browser source with the album art,
title, artist, who requested it, a progress bar, and optionally the next requests. Transparent background, in the
album's colours, with Requestify's shapes and motion.

- One fixed link, `http://127.0.0.1:<port>/overlay`, with "Link kopiëren" and "Voorbeeld openen". When the port is taken
  the card says so; it never moves to another port, as that would break the source in OBS.
- Options: compact or large; always visible, or 10 s per new song; next requests on or off; hide donor names.
- Paused or nothing playing: it fades out. Requestify closed: the page hides itself and reconnects by itself.
- A song whose requester is unknown claims neither a requester nor own music.

**How.** `core/overlay/` on the bundled `jdk.httpserver`, only started while it is on. State goes out over Server-Sent
Events when it changes; the page runs the progress bar itself. It only reads flows that exist, and an open overlay does not
count as "engaged".

**Security.** Bound to 127.0.0.1, read only (GET), the `Host` header is checked (DNS rebinding), no CORS headers, a strict
Content-Security-Policy, and every title and name is written as text, never as HTML: viewers choose them. A limit on open
connections.

## The audit

Nine auditors, one per area, and one that followed whole flows across the app; each list was checked by a skeptic who tried
to refute it. What was confirmed is fixed test-first, one commit per fix; the commit messages are the record.

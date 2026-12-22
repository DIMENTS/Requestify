# Requestify 0.4.1

A small release after 0.4.0: requests that went wrong without anyone being told, and an overlay that cut off letters.

## 1. A donation or cheer can ask for a song by name

**Before:** only a Spotify link made a donation or cheer a request. `!sr Bohemian Rhapsody` in a donation did nothing and
nobody was told; in a cheer it became a free request, without the priority the Bits should give.

**Now:** the request command with a name behind it is a paid request too (`core/intake/PaidAsk.kt`).

- The command may be anywhere in the message, as who pays often starts with a greeting. The name is what follows it on
  that line. It is the command as the streamer named it, and it also works while `!sr` in chat is off.
- Without the command and without a link it stays a message, and nothing is said. A link anywhere still wins.
- **Why it was links only:** a paid request cannot be refunded, so a wrong match costs the viewer money. That still
  holds, but asking by name and getting nothing costs them the same. The reply names the song that was added, so a wrong
  match is seen at once, and the streamer can add the right one by hand.
- **Too few Bits:** `!sr <name>` stays the free request it was. If chat does not take it (`!sr` is off, or not at the start
  of the message), it is refused as below the minimum and listed. `TwitchChat` and `BitsSource` get the same cheer from
  Twitch and decide this the same way: `BitsSourceTest.chatAndBitsNeverBothTakeOneCheer`.
- **Cheermotes:** `channel.cheer` has them in its text without marking them, and channels have their own. The words that
  add up to the cheered Bits are left out, so `Cheer100 !sr Blink182` searches for Blink182.

## 2. A link that is not Spotify's gets an answer

**Before:** `!sr` with a YouTube link was sent to Spotify as text to search for.

**Now:** chat answers that it is no Spotify link and that a name works too. The search field, the blacklist and the
Rejected list say the same. A name beside such a link is searched for without the link. In a donation or cheer such a link
is only a request behind the command.

It is saved as `RejectReason.NotATrack("other_link")`, not as a reason of its own: 0.4.0 cannot read a rejected.json with a
reason it does not know, and says "only tracks can be requested" for a kind it does not know.

## 3. README and the text of 0.4.0

- New screenshots, and the overlay, all made on Windows for its fonts. The overlay's pictures are the real page with
  made-up requests, taken in Edge.
- The 0.4.0 text on GitHub promises that donations made while Requestify was off are picked up. That is so for DonoLink,
  not for StreamElements. To be corrected by hand, under *Niets raakt kwijt* and *Nothing gets lost*:
  - NL: "Kanaalpunten en DonoLink-donaties van toen Requestify uit stond of geen verbinding had, worden alsnog opgehaald.
    Bij StreamElements kan dat niet."
  - EN: "Channel Points and DonoLink donations from while Requestify was off or disconnected are picked up after all. With
    StreamElements that isn’t possible."

## 4. The overlay cut off the g and the y

Found in the new pictures. Segoe UI reaches further below the line than the overlay's lines were high, so on Windows
"Levitating" lost the end of its g; on Linux, with other fonts, this never showed. Each line now has room for it. Checked
in Edge on Windows, old beside new, with short and long titles in both sizes: nothing is cut off, and a card with a title of
two lines is as high as it was.

## Manual checks (Windows, a real stream)

- [ ] The 0.4.0 text on GitHub is corrected (see 3).
- [ ] A donation through your own platform with `!sr` and a name comes in as paid, and the reply names the song.
- [ ] A cheer with `!sr` and a name comes in once, as Bits. (Twitch only sends a real cheer; the tests use its format.)
- [ ] `!sr` with a YouTube link gets the answer about Spotify links.

## Release text

```markdown
## Nieuw in 0.4.1
- **Donaties en Bits op naam:** zet `!sr` en de naam van een nummer in het bericht, en het is een betaald verzoek. Een Spotify-link werkt natuurlijk nog steeds.
- **Duidelijk antwoord bij andere links:** wie `!sr` met een YouTube-link stuurt, hoort dat alleen een Spotify-link of een naam werkt.
- **Overlay:** letters zoals de g en de y worden niet meer afgesneden. Ververs de bron in OBS als je dat nog wel ziet.

---

## New in 0.4.1
- **Donations and Bits by name:** put `!sr` and the name of a song in the message, and it is a paid request. A Spotify link still works too, of course.
- **A clear answer to other links:** anyone who sends `!sr` with a YouTube link hears that only a Spotify link or a name works.
- **Overlay:** letters such as the g and the y are no longer cut off. Refresh the source in OBS if you still see that.
```

# Audit en nieuwe functies — handmatige checks

De audit van 21 en 22 december is op Linux gebouwd en getest. Daar is de app ook echt gestart: met gegevens uit 0.3.4,
de laatste ronde, een verzoek verwijderen en terugzetten, de overlay in een browser en afsluiten via het systeemvak, en
daarna is 0.3.4 weer op dezelfde gegevens gestart. Deze checks gaan over wat alleen Windows, een echte stream of een
geïnstalleerde versie kan laten zien. Begin met deel A: gaat daar iets mis, dan hoeft de rest nog niet.

Alle commando's zijn voor PowerShell, vanuit de projectmap.

## A. Eerst: draait alles op Windows?

1. **De hele testsuite:** `.\gradlew.bat jvmTest`. Op Linux slaagt alles, behalve 36 tests die Windows nodig hebben
   (vergrendelde bestanden en versleutelde sleutels).
   - [ ] Alle tests slagen, ook die 36.
2. **Je eigen gegevens.** Kopieer eerst `%APPDATA%\Requestify` naar een andere map. Bouw en installeer daarna:
   `.\gradlew.bat packageRequestifyExe`, en open het bestand in `build\installer\exe\`.
   - [ ] Je koppelingen, regels, blacklist, wachtrij en Logboek zijn er nog.
   - [ ] Er is geen welkomstwizard.
   - [ ] `!voteskip` en het seintje bij een nummer staan uit (*Koppelingen* → *Twitch*), en de overlay ook.

## B. De nieuwe functies, met je eigen Spotify en Twitch

3. **Laatste ronde.** Zet een paar verzoeken in de wachtrij en kies *Laatste ronde* met het pijltje naast de
   verzoekenknop.
   - [ ] De wachtrij speelt door, en `!sr` krijgt als antwoord dat het de laatste ronde is.
   - [ ] Een betaald verzoek komt er nog wel bij.
   - [ ] Is de wachtrij leeg, dan gaat je eigen muziek gewoon verder.
4. **`!requests`** vanaf een moderatoraccount, terwijl je live bent: `open`, `laatste` en `dicht`.
   - [ ] De knop in de app verandert mee, en het Logboek noemt wie het deed.
   - [ ] Een gewone kijker krijgt geen antwoord en verandert niets.
5. **`!queue` en `!sr`.**
   - [ ] De geschatte wachttijd klopt ongeveer met wat er echt gebeurt.
6. **`!blacklist 2` en `!blacklist @kijker`.**
   - [ ] Alleen dat nummer of die kijker staat daarna op de blacklist.
7. **`!voteskip`.** Zet *Nummers wegstemmen* aan met 2 stemmen, en stem met twee accounts.
   - [ ] Een gratis verzoek wordt overgeslagen; een betaald verzoek en je eigen muziek niet.
8. **Seintje bij je nummer.** Zet het aan en vraag een nummer aan dat pas na vijf minuten begint.
   - [ ] De kijker krijgt één bericht, op het moment dat het nummer begint.
9. **Herstellen.** Verwijder een verzoek en klik op *Ongedaan maken*. Kies bij een ander verzoek *Als volgende* en bij
   een gespeeld nummer *Terug in de wachtrij*.
   - [ ] Het verzoek staat weer op zijn oude plek; de andere twee staan vooraan.

## C. De overlay in OBS

10. *Instellingen* → *Overlay voor OBS* → aanzetten, en de drie stappen volgen.
    - [ ] Nummer, aanvrager en hoes kloppen, en de achtergrond is doorzichtig.
    - [ ] Met dezelfde bron in twee scènes loopt de overlay na het wisselen gewoon door.
    - [ ] Sluit Requestify en start het weer: de overlay komt vanzelf terug zonder iets te verversen.
    - [ ] Start OBS vóór Requestify: zie je niets, dan helpt één keer verversen (dat staat ook in de app).

## D. Het systeemvak en afsluiten

11. **Het menu.** Rechtsklik op het pictogram terwijl er iets speelt.
    - [ ] Je ziet welk nummer speelt; overslaan, pauzeren en verzoeken openen, laatste ronde of sluiten werken.
    - [ ] Wat nu niet kan, is grijs.
12. **Afsluiten** via het systeemvak terwijl er net een verzoek binnenkomt.
    - [ ] Het venster en het pictogram zijn weg en komen niet terug; na een nieuwe start staat het verzoek er nog.
13. **Windows afsluiten** terwijl Requestify draait.
    - [ ] Windows wacht niet op Requestify, en na het opstarten is er niets kwijt.

## E. Bijwerken

Dit kan pas met een versie op GitHub: een echte release, of een pre-release terwijl `REQUESTIFY_UPDATE_PRERELEASES=1`
staat.

14. **Van 0.3.4 naar de nieuwe versie**, via *Nu bijwerken* en ook een keer via een gewone start.
    - [ ] Requestify is maar heel even weg en komt met de nieuwe versie terug.
    - [ ] In de laatste ronde kun je *Nu bijwerken* niet gebruiken.
15. **Tijdens het installeren** nog een keer op het pictogram van Requestify dubbelklikken.
    - [ ] De installatie gaat door, en daarna draait er één Requestify.

## F. Als het misgaat

16. **Een crash.** Start de geïnstalleerde Requestify met de omgevingsvariabele `REQUESTIFY_TEST_CRASH_AFTER_S=30`.
    - [ ] Requestify start zichzelf opnieuw en zegt dat ook.
    - [ ] Crasht het meteen weer, dan komt er één melding en geen eindeloze reeks herstarts.

## G. Het scherm

17. **Vergroting.** Zet Windows op 150% en 175% op een Full HD-scherm.
    - [ ] Het venster past helemaal op het scherm, ook na het verslepen naar een ander scherm.
18. **Schermlezer** (Verteller: Windows-toets + Ctrl + Enter), in de geïnstalleerde versie.
    - [ ] De knoppen hebben een naam, en *Ongedaan maken* wordt voorgelezen als het verschijnt.

## H. Voor de release

19. **De screenshots in de README** laten de knop met het pijltje nog niet zien. Maak ze op Windows opnieuw, dan klopt ook
    het lettertype; het commando staat in `docs/development.md`.
    - [ ] De nieuwe afbeeldingen staan in `docs/images/nl` en `docs/images/en`.

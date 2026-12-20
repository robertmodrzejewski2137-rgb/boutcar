# RaceBot (mod Fabric 1.21.4)

Twoja postac sama: klika NPC "wyscigi lodek", wsiada do lodki, jedzie po lodzie
(trzyma srodek toru, hamuje przed bandami), uzywa przedmiotow (Shift), a po
teleporcie na spawn odklada skarpety do enderchesta i zaczyna od nowa.

## Jak zbudowac z GitHuba
1. Utworz repo na GitHubie i wrzuc cala zawartosc tego folderu.
2. Zakladka **Actions** -> workflow **build** -> po zakonczeniu pobierz artefakt **racebot-mod**.
3. Rozpakuj, wez plik `racebot-1.0.0.jar` (NIE `-sources`) i wrzuc do `.minecraft/mods`.
4. Potrzebujesz Fabric Loader + Fabric API dla Minecrafta 1.21.4.

## Uzycie
- Wejdz na serwer i stan **przy NPC** (blisko enderchesta). Po ok. 5 s bot startuje sam.
- Klawisz **K** wlacza / wylacza bota (zmienisz w Sterowaniu -> RaceBot).

## Ustawienia
Na gorze pliku `src/main/java/pl/racebot/RaceBotClient.java` (napis NPC, nazwa nagrody, odleglosci).
Inna wersja Minecrafta: zmien wartosci w `gradle.properties` i `fabric.mod.json`.

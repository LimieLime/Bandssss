# Nan (server-side Fabric mod, MC 1.21.11)

- `/nan [amount] [yes|no archers] [inf] [effects]` gives you a Nan Rod (ops only, default 30, max 5000). `inf` = infinite use (reel = spawn, reel = vanish, forever).
  Extra effects: comma separated, number = level, e.g. `/nan 50 resistance:2,fire_resistance`.
- Reel the rod once: ender pearls rain from the sky, a Nan spawns where each lands.
- Reel again: they all vanish (no death / leave message) and the rod is used up.
- Optional skin: put a signed skin `value` + `signature` into `config/nan.json`.

Build: push to GitHub, open the Actions tab, download the `nan-mod` artifact, drop the jar in `mods/`.
Needs Fabric API on the server. Players need nothing installed.

- `/nan ally <player>` / `/nan unally <player>` (anyone): your Nan protect that player too. One-way, resets on restart.
- Nan copy your armor trims and fight enemy Nan.

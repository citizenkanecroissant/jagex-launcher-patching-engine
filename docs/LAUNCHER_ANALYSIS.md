# How the Jagex Launcher works

What the engine depends on: how the launcher stores its files, where its list of clients is, how it updates itself, and where
Jagex publishes new versions. [`README.md`](../README.md#how-it-works) describes how the engine uses this.

- [The files inside the exe](#the-files-inside-the-exe)
- [The encrypted ZIP](#the-encrypted-zip)
- [Signatures](#signatures)
- [The list of clients](#the-list-of-clients)
- [Changing the page safely](#changing-the-page-safely)
- [The launcher's own update](#the-launchers-own-update)
- [Jagex's update server](#jagexs-update-server)

## The files inside the exe

`JagexLauncher.exe` has an encrypted ZIP at its end. `dumpDatastore` writes its files to a folder. The important ones are:

| File | What it is |
|---|---|
| `assets/index-<hash>.js` | The **page**: all code of the launcher's window, in one minified file |
| `index.html` | Loads the page |
| `oauth.html`, `game_session_server_auth.html`, `game_client_auth.html` | Pages of the sign-in |
| `<client>.yaml` | The workflow of a client: how to find, install and start it |
| `selfupdate.yaml` | The workflow of the launcher's own update |

A workflow is a list of named steps. Each step has a type, such as `fileExists`, `launch` or `shutdown`, and says which step comes
next.

## The encrypted ZIP

It comes after the last section of the exe, and starts with the text `SSNSS1`. The same text is also in the program code, so only
look for it after the last section. Numbers are 32 bits, big-endian.

| Field | Size in bytes |
|---|---|
| `SSNSS1` | 6 |
| Iterations | 4 |
| Length of the salt, and the salt | 4 + length |
| Length of the IV, and the IV | 4 + length |
| Length of the encrypted data | 4 |
| Password | iterations / 32, rounded down |
| Encrypted data | As given above |
| GCM tag | 16 |

- **Encryption:** AES-256-GCM, without additional data.
- **Key:** PBKDF2-HMAC-SHA1 over the password, with the salt and the iterations. In the password, the two bytes of every pair are
  swapped first, except those of the last pair. The last pair only matters when the length is even.
- The number of iterations, and so the length of the password, is different in every version. Always read them from the file.

Everything that is needed for the key is in the file. So the encryption hides the files but does not protect them, and the tag
only shows damage. The engine encrypts with the same key and IV, which is only acceptable because the key is not a secret.

## Signatures

Jagex signs the exe (Authenticode). The signature is at the end of the file, after the GCM tag. The launcher does not read it when
it opens the ZIP, and `Datastore` leaves it out when it writes a changed exe.

So a changed launcher has no valid signature. It still runs, but Windows or a virus scanner may warn about it.

## The list of clients

The list under "Game client" is not in a file of its own. It comes from several places in the page, each with the client's id as
the key. The rules in [`patch-rules.json`](../src/main/resources/patch-rules.json) add a client by copying what is there for
`osrs_ehc`, the official client:

| Rule | What it adds |
|---|---|
| `enum-member` | The id, in the list of all client ids |
| `config-clone` | The settings: the game, the workflow file, and that it is made by a third party |
| `clients-array` | The id, in the list of Old School RuneScape clients. This makes it show up |
| `name-maps` | The name that people see, in every language |
| `sizes-clone` | The disk space that it needs. Without this, the page fails when it looks that up |
| `short-code` | The code for the launcher's statistics: the first four letters of the id |

The client's workflow, `<client id>.yaml`, is added to the ZIP.

## Changing the page safely

- The short names in the page, such as `Xe`, are different in every version.
  [Writing rules that last](RULESET_RELEASE.md#writing-rules-that-last) describes what to use instead.
- **What a rule inserts must leave valid JavaScript.** One syntax error anywhere stops the whole page: the launcher's window then
  never opens. Add code beside what is there rather than replacing half an expression, such as one side of a `? :`.
- The engine does not check the syntax. The tests of
  [multi-account](https://github.com/citizenkanecroissant/jagex-launcher-multiaccount-plugin) do, on the whole changed page
  (`nodeCheck`). For a plugin of your own, `node --check` does the same.

## The launcher's own update

`selfupdate.yaml` describes it. The steps that matter here, in order:

| Step | What it does |
|---|---|
| `selfUpdateCheck` | Looks for a new version, when the launcher opens and later while it is open |
| `updateDownload` | Downloads the new version to a folder in `%TEMP%` whose name is a checksum: a list of files, `self-update.json`, and the pieces |
| `updateCopyHost`, `updateRestart` | Copy the launcher to that folder, close it, and start the copy |
| `applyKillProcess` | The copy closes what still runs of the launcher |
| `applyUpdate` | Puts the new files in place, made from the pieces |
| `applyRelaunch` | Starts the new launcher |

- The names in the file have more parts, such as `updateCopyHost-win`.
- The whole update runs the `selfupdate.yaml` of the **old** launcher. The new one is stock.
- The later steps get what they need from environment variables, such as `SU_TARGET_DIR` (the launcher's folder), `SU_UPDATE_DIR`
  (the download) and `SU_RELAUNCH_EXE` (the exe).
- When the launcher's folder is not writable, the update asks for administrator rights.

[`UPDATE_FLOW.md`](UPDATE_FLOW.md) describes the steps that the engine adds.

## Jagex's update server

Our tests download stock launchers from the server where the launcher gets its updates (`LauncherSource`). The PCs of players never
do this for us. Everything is under `https://jagex.akamaized.net/direct6/launcher-win-x86_64/`:

| Address | What it is |
|---|---|
| `alias.json` | The id of the current version of every channel: `launcher-win-x86_64.<channel>` |
| `metafile/<id>/metafile.json` | The version, its files with their sizes, and the checksums (SHA-256) of all pieces |
| `pieces/<first two characters>/<checksum>.solidpiece` | One piece |

- The channels are `production`, `production-last` (the version before), `staging` and `pre-release`.
- To get the files, put the pieces behind each other, and cut the result by the sizes of the files. The list also has pads: gaps
  that belong to no file.
- A piece starts with a header of 6 bytes. When its last two bytes are `00 02`, the rest is compressed with gzip. The checksum
  is that of the unpacked data.
- `LauncherSource` downloads only the pieces of `JagexLauncher.exe`: less than 20 MB of more than 400.
- The list of files has no signature. So `LauncherSource` checks the pieces, and then that the exe has a valid signature of
  Jagex Limited, because the tests run code from the page.

`self-update.json`, which the launcher downloads for its own update, has the same format (`Metafile`).

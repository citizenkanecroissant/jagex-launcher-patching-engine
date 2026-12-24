# Fixing a ruleset, and making releases

What to do when a launcher update breaks a rule (1 to 3), and how to release a ruleset, the engine or a plugin (4 and 5). It is
the same for the engine and our plugins; a plugin of your own can do it like multi-account does. The rules of a plugin are in the
repository of that plugin.

## 1. See what is wrong

`new-launcher.yml` fails on GitHub when a new launcher breaks something. On your PC, this tests the rules on the newest launcher:

```powershell
.\mvnw.cmd compile exec:exec@checkRulesLauncher
```

It names every rule that does not fit, and why. A line such as "way 1 of 2 finds nothing any more" is a warning: the rule still
works, but repair it before the other way breaks too. For multi-account, run `.\mvnw.cmd verify` there.

To compare the new page with the one before, write both to a folder:

```powershell
.\mvnw.cmd compile exec:exec@dumpDatastore "-DdatastoreDir=target/new"
.\mvnw.cmd compile exec:exec@dumpDatastore "-DdatastoreDir=target/old" -Dexe=production-last
```

### Let the tool suggest a fix

`suggestRules` compares the previous launcher with the new one. For each pattern that no longer fits, it looks up the code that it
matches in the old launcher, finds that code back in the new one, and suggests a pattern that fits both:

```powershell
.\mvnw.cmd test-compile exec:exec@suggestRules
.\mvnw.cmd test-compile exec:exec@suggestRules "-Druleset=..\jagex-launcher-multiaccount-plugin\src\main\resources\patch-rules-mca.json"
```

| Option | |
|---|---|
| `-Druleset=<file>` | Another ruleset than the engine's. The code that it inserts has to be next to it |
| `-DoldLauncher=`, `-DnewLauncher=` | Other launchers than `production-last` and `production`: a channel, a `JagexLauncher.exe`, or a page that `dumpDatastore` wrote |

It writes the ruleset with its suggestions to `target/suggested-rules.json`, and says whether that fits both launchers. It never
changes the real ruleset. **Check every place yourself:** compare the `old` and `new` code that it prints. It can find the right
code while that code now does something else.

- **found**: the place looks like the old one and no other place does, or another way finds the same name.
- **NOT SURE**: look at both places that it prints. This suggestion is not in the file.
- **field ... is gone**: a field that the inserted code uses has another name. It prints the likely one. Change the inserted code
  yourself.

Players never get this tool, and the engine never guesses.

## 2. Fix the rules

Most fixes only change the ruleset: `src/main/resources/patch-rules.json` in the engine, `patch-rules-mca.json` in multi-account.
Raise its `rulesetVersion` too.

To try the engine's ruleset without building, put it in a folder and name that folder in `-Dbetterjagexlauncher.rulesDir` or in the
environment variable `BETTERJAGEXLAUNCHER_RULES_DIR`. Multi-account has to be built. The custom client
plugin has no ruleset: it uses that of the engine.

### Writing rules that last

The launcher's build tool picks new short names (`e`, `Xe`) in every version. Never put one in a rule. Hold on to log texts, field
names and test ids instead. A pattern that takes one over must take all of it, `[\\w$]+`: it can be longer in the next version.
`verify` tests this with `renamedPageCheck`, and with `renamePage` in multi-account.

```json
"names": {
  "logout": ["([\\w$]+)=[\\w$]+=>async\\([\\w$]+,[\\w$]+\\)=>\\{[\\w$]+\\(`Logging out of account", "\\blogout:([\\w$]+),"],
  "loginType": { "optional": true, "find": ["..."] }
},
"rules": [{ "id": "...", "needs": ["accountId"], "feature": "adding accounts", ... }]
```

| Field | What it does |
|---|---|
| `names` | What the launcher calls the functions that several rules use. They are looked up in the original page, before any rule. Use them as `{{logout}}`, in patterns too. Only for names that hold in the whole page |
| ↳ ways | Each name has one or more. Take ways that use different texts, so that one change does not break them all. A way that uses another group than 1: `{"pattern": "...", "group": 2}` |
| ↳ `optional` | A name that is nowhere becomes `null`; the inserted code has to check for that |
| `needs` | Field names of the launcher that the inserted code uses. When one is gone, the rule does not fit. Without this, the rule could still fit while its code does the wrong thing |
| `feature` | What the player loses without this rule. When it does not fit, all rules of that feature are left out and the rest is applied. Only for rules that the plugin is safe without |

`Rule` describes all other fields. The engine never guesses. A rule does not fit when a name has more than one result, when two
ways do not agree, or when its pattern matches more than one place and it has no `match`.

[Changing the page safely](LAUNCHER_ANALYSIS.md#changing-the-page-safely) describes what the inserted code must not do.

## 3. Test the fix

```powershell
.\mvnw.cmd verify
.\mvnw.cmd verify -Dexe=production-last
```

Both launchers matter: a fix that only fits the new one breaks the plugin for players who have not updated yet.

After a change in the engine, also test multi-account and the custom client plugin with it; see
[From a change to `main`](../CONTRIBUTING.md#from-a-change-to-main).

`checkRulesLauncher` prints the checksum of the changed page. When a change of the rules should make no difference, it stays the
same.

## 4. Make a release

| Workflow, under Actions on GitHub | Makes a draft release of | Tag | In |
|---|---|---|---|
| `release` | The engine with [the installer](../README.md#the-installer), or the plugin | `v<version>` | The engine and every plugin of `plugins.json` |
| `release-ruleset` | Only a ruleset, when the program itself does not have to change | `rules-v<rulesetVersion>` | The engine and multi-account |

[`CONTRIBUTING.md`](../CONTRIBUTING.md) describes how a change gets into `main`.

1. Raise the version: `version` in `pom.xml`, or `rulesetVersion` in the ruleset.
2. Merge into `main` and start the workflow there. It tests on the current and the previous launcher, builds, signs, and makes a
   **draft**, which players do not see. `release` puts the version of the current launcher in the jar, as `Tested-Launcher`, and
   for the engine it also tests the installer.
3. Look at the draft and publish it. Keep "Set as the latest release" on: clients only look at the latest one. To cancel, delete
   the draft. Never delete a published release: the manifest of the newest one refers to files of older ones.

When both change, release the engine first. The plugins need no change for a new engine version: on your computer they build with the
newest engine in your local Maven repository, and on GitHub with the one that was just built.

The workflow stops when:

- the branch is not `main`;
- the signing key is missing, or is another one than for the last release;
- the address or public key of the updates is not filled in, or is not that of this repository and signing key;
- the version is not higher than the released one, or its tag exists;
- there is a draft already, or there are releases but none is the latest.

`release-ruleset` has two options for what the ruleset is for:

- **fingerprint**: only for one launcher: its channel, such as `production`, or the checksum of its page. Normally empty: for
  every launcher.
- **min_plugin** (multi-account): the oldest plugin version that has the code that the rules insert.

### The signing key

Clients only accept a manifest that is signed with the key they know. Make it once:

```powershell
java -jar target\launcher-patcher-<version>.jar newSigningKey <folder outside the repository>
```

It never replaces an existing key.

- The content of `signing-key.private` goes into the secret `BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY` of the environment `release`
  on GitHub (Settings, Environments). Let that environment ask for your approval and allow only `main`; a secret of the repository
  can be read by a workflow on any branch. Keep a copy in a safe place. When it is lost, clients accept nothing new until they are
  installed again.
- The content of `signing-key.public` goes into the settings, together with the address of the updates:

| Repository | File | Address | Public key |
|---|---|---|---|
| Engine | `src/main/resources/launcher-patcher.properties` | `channel.url` | `channel.signingKey` |
| Multi-account | `src/main/resources/mca.properties` | `update.url` | `update.key` |
| Custom client plugin | `ClientComponentProvider.java` | `UPDATE_URL` | `UPDATE_KEY` |
| A plugin of your own | Where you want | What `updateUrl()` returns | What `updateKey()` returns |

The address is `https://github.com/<owner>/<repository>/releases/latest/download/manifest.json`.

The address cannot change any more after the first release: installed versions keep looking there, and refuse a manifest for
another address. So do not rename or move a repository.

### What is in a release

The new file, `manifest.json`, and its signature `manifest.json.sig`. A release of the engine also has the installer; one of only
its ruleset takes over the installer of the release before. So players can always download it from
`https://github.com/<owner>/<repository>/releases/latest/download/BetterJagexLauncherSetup.exe`.

Clients only look at the latest release, so the manifest lists everything that is released. The workflow takes over the entries of
the release before, after checking its signature. It keeps the ten newest rulesets.

| Entry | What it is |
|---|---|
| `address` | The address of the updates. Clients refuse the manifest of another repository, also when the key is the same |
| `generatedUtc` | When it was made. Clients refuse one that is older than what they have |
| `rulesets` | Per ruleset: its version, the launcher it is for (`fingerprint`), and the oldest plugin that it works with (`minPluginVersion`) |
| `patcher.latest` | The engine |
| `components.<id>` | A plugin, with the lowest engine level that it works with (`minEngineVersion`): `SelfUpdate.ENGINE_VERSION`, not the version of the engine |
| `plugins` | In the manifest of the engine: the list of the installer, from `plugins.json` |

Every ruleset, engine and plugin also has the address and the checksum of its file.

`src/main/scripts/release.sh` makes all this with the commands `publishComponent` and `publishRule`. You can also run those
yourself. They only prepare the files, in an empty folder, and read them back as a client does:

- The private key must be in the environment variable `BETTERJAGEXLAUNCHER_CHANNEL_PRIVATE_KEY`.
- They refuse a jar whose address or public key is not filled in, or whose public key is that of another private key. With
  `--base-url`, the address of the files, they also refuse a jar that looks for updates in another repository on GitHub.
- `publishRule` checks this for the jar in `--jar=<engine or plugin>`, which is required with `--base-url`.
- `publishComponent` accepts a plugin without updates with `--no-updates`.

To try it, make a throwaway key:

```powershell
java -jar target\launcher-patcher-<version>.jar publishRule src\main\resources\patch-rules.json target\try
```

## 5. After publishing

Open the launcher on a PC with an older version of the plugin. Within 10 minutes a [card](UPDATE_FLOW.md#the-card-about-our-own-update)
says that the update is ready; delete `last-check` in the folder `components` to get it at once. Close the launcher and open it
again: the card says how it went. If it does not come, look in `check.log` and `update.log`;
[Where to look](UPDATE_FLOW.md#where-to-look-when-something-is-wrong) says where they are.

A ruleset that does not fit is skipped, and a plugin or engine that cannot be added does not replace the one that works;
[Adding the plugins](UPDATE_FLOW.md#adding-the-plugins) describes the order. The engine cannot see that inserted code does the
wrong thing, so test before you publish.

To replace a bad release, publish a higher version. Making an older release the latest again does not help: clients that have seen
the newer manifest refuse the older one.

The newest ruleset that fits is used. So a later one for every launcher replaces an earlier one for exactly one launcher.

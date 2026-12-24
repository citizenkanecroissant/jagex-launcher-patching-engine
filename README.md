# Jagex Launcher Patching Engine

Adds things to the Jagex Launcher, and takes them out again. The engine is a Java library and command line tool, with
[an installer](#the-installer) for players. It knows how to change a launcher but has nothing to add by itself: that comes from
**plugins**.

The table below has two of them. The engine works with any other plugin too: anyone can
[write one](#writing-a-plugin), and several can be installed together. A plugin can change texts and styling, add buttons and lists
to the launcher's window, run its own logic, or show data from a web service (REST).

> Not made or approved by Jagex. It changes the Jagex Launcher on your PC, so using it is at your own risk.

| Repository | What it is |
|---|---|
| **This one** | The engine. Plugins depend on it, and it has no code for any of them |
| [`jagex-launcher-multiaccount-plugin`](https://github.com/citizenkanecroissant/jagex-launcher-multiaccount-plugin) | A plugin that adds switching between accounts |
| [`jagex-launcher-custom-client-plugin`](https://github.com/citizenkanecroissant/jagex-launcher-custom-client-plugin) | A plugin that adds a client of your own to the launcher |

- [For players](#for-players)
- [Quick start](#quick-start)
- [How it works](#how-it-works)
- [Writing a plugin](#writing-a-plugin)
- [Commands](#commands)
- [Developer tasks](#developer-tasks)
- [The installer](#the-installer)
- [Project layout](#project-layout)
- [When the Jagex Launcher updates](#when-the-jagex-launcher-updates)
- [Releases](#releases)
- [The ruleset channel](#the-ruleset-channel)
- [Continuous integration](#continuous-integration)
- [Troubleshooting](#troubleshooting)
- [Report a problem](#report-a-problem)

| Document | What is in it |
|---|---|
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | How we work: branches, pull requests, and when GitHub builds |
| [`UPDATE_FLOW.md`](docs/UPDATE_FLOW.md) | What happens when the launcher updates itself, in flowcharts, and the limits of our part in it |
| [`RULESET_RELEASE.md`](docs/RULESET_RELEASE.md) | How to fix and test a ruleset, and how to make a release |
| [`LAUNCHER_ANALYSIS.md`](docs/LAUNCHER_ANALYSIS.md) | How the launcher stores its files, clients and updates |

## For players

You need Windows and the Jagex Launcher.

1. Download [`BetterJagexLauncherSetup.exe`](https://github.com/citizenkanecroissant/jagex-launcher-patching-engine/releases/latest/download/BetterJagexLauncherSetup.exe).
2. Close the launcher, run the installer and tick what you want. Windows may warn that it does not know the publisher: the
   installer is not signed with a certificate.
3. Start the launcher as always. When Jagex updates it, the plugins come back by themselves.

![The installer, with a list of plugins in which Multi-account is ticked](docs/images/installer.png)

While the launcher updates, its own screen shows what happens to your plugins, and whether they work with the new version:

![The launcher's update screen: at the left it downloads, at the right everything is ready](docs/images/update-screen.png)

While the launcher is open, it looks for updates of the plugins and the engine every 10 minutes. They are downloaded at once, and
installed when you close the launcher. A card in the corner of the launcher says when
one is ready, and at the next start whether it was installed.

To remove one, run the installer again and untick it. To remove everything, uninstall "Better Jagex Launcher" in Windows' installed
apps.

## Quick start

This is for developers. You need Windows, JDK 21 or newer, and Node.js for a test. The Maven wrapper downloads Maven itself.

```powershell
.\mvnw.cmd clean install
```

This builds the engine, runs all tests and puts it in your local Maven repository, where the plugins find it as
`better.jagexlauncher:launcher-patcher`. Repeat it whenever the engine changes. The tests download the newest launcher from
Jagex, and never change the one on your PC; `-DskipLauncherTests` leaves out the tests that need it.

The engine itself runs on Java 11 and has no dependencies.

## How it works

The launcher's window is a web page. Its files are in an encrypted ZIP at the end of `JagexLauncher.exe`, together with what is
needed to make the key. To change the launcher, the engine:

1. finds the ZIP in the exe, makes the key and decrypts it (`Datastore`);
2. changes the page as the plugin's **ruleset** says (`RuleEngine`): a list of what to find and what to insert there. The
   rules look for names that stay the same between launcher versions;
3. adds the plugin's **workflows**: files that tell the launcher how to check for a client and start it;
4. encrypts everything again with the same key, and writes the exe in one move.

All of this happens in memory. If a required rule does not fit, nothing is written.

### Components

Whatever a plugin adds is a **component**. `ComponentManager` keeps track of them in
`%LOCALAPPDATA%\Jagex Launcher\components`:

| File or folder | What it is |
|---|---|
| `state.json` | Which components are installed, their folders, and the answers to their questions |
| `backup` | The stock launcher: as Jagex made it, without our changes |
| `jars` | A copy of each plugin, so that adding or removing one does not lose the others |
| `launcher-patcher-<version>.jar` | The engine's copy of itself, which the launcher runs. Removed with the last component |
| `pending`, `channel` | Newer versions and rulesets that were downloaded |
| `rules` | Per component, the last downloaded ruleset that worked |
| `lock` | Held while something changes the launcher, so that an installer and an update wait for each other |
| `update.log`, `update-screen.json`, `swap-tried` | Of the launcher's last update; see [Where to look](docs/UPDATE_FLOW.md#where-to-look-when-something-is-wrong) |
| `update-notice.json` | What the [card about our own update](docs/UPDATE_FLOW.md#the-card-about-our-own-update) says |
| `check.log`, `check.lock`, `last-check`, `tried` | Of the check for newer versions while the launcher is open |

- **Adding** changes the launcher, then writes the component's registry entries. Another version of a component that is already
  there replaces it, but an older one never replaces a newer one. An installer with an older engine lets the newer one do the
  work.
- **Removing** does not undo changes one by one. It starts from the stock launcher in `backup` and applies the components that
  are left. Without a Jagex Launcher it only clears the records.

A launcher that was changed by something else is never saved as stock. Components can be added to it, but not removed; reinstall
the Jagex Launcher first.

## Writing a plugin

Anyone can write a plugin. It is a jar that depends on this engine, implements `ComponentProvider` and names that class in
`META-INF/services/better.jagexlauncher.launcher.core.ComponentProvider`. The engine finds it when both jars are on the
classpath. Only `id()` and `label()` are required:

| Method | What it supplies |
|---|---|
| `id()` | The name to add and remove it by. Never change it |
| `label()`, `description()` | What people see |
| `clientId()` | The client's id in the launcher: only letters, digits, `_` and `$`, and no digit at the start. By default the same as `id()` |
| `order()` | Components are applied lowest first; by default 100 |
| `rulesetJson()` | The ruleset: what to change in the page. Without one the launcher does not change at all, also not by `workflowYamls()` and `postApply()` |
| `engineRules()` | Whether that is the engine's own ruleset for clients, so that released fixes of it are used too; by default no |
| `updateUrl()`, `updateKey()` | The address of the manifest with new versions, and the public key it is signed with; by default no updates |
| `vars()` | Extra `{{placeholders}}` for the ruleset |
| `workflowYamls()` | Workflows to add, by file name |
| `registryEntries()` | Registry keys to write, and to delete on removal |
| `postApply()` | Changes to other files of the launcher than the page |
| `questions()`, `check()`, `configure()`, `prepare()` | For a plugin that must [ask something first](#a-plugin-with-questions) |

### An example

This is a whole plugin. It changes the heading **Recent Updates** in the launcher to **Recent Updates - Hello!**:

```java
package example;

import better.jagexlauncher.launcher.core.ComponentProvider;
import better.jagexlauncher.launcher.core.RulesRepository;

public final class HelloPlugin implements ComponentProvider {

    @Override
    public String id() {
        return "hello";
    }

    @Override
    public String label() {
        return "Hello";
    }

    @Override
    public String rulesetJson() {
        return RulesRepository.loadText("hello-rules.json");
    }
}
```

What it changes is in `src/main/resources/hello-rules.json`:

```json
{
  "schemaVersion": 1,
  "rulesetVersion": 1,
  "rules": [{
    "id": "hello",
    "marker": "\"Recent Updates - Hello!\"",
    "pattern": "\"Recent Updates\"",
    "op": "replace",
    "template": "\"Recent Updates - Hello!\""
  }]
}
```

`pattern` is what to find in the launcher's page, and `template` what to put there. `marker` is a text that shows that the rule
was applied already. [`Rule`](src/main/java/better/jagexlauncher/launcher/core/Rule.java) describes all fields, and
[Writing rules that last](docs/RULESET_RELEASE.md#writing-rules-that-last) how to find a place that is also there in the next
launcher version.

For a larger example, see [multi-account](https://github.com/citizenkanecroissant/jagex-launcher-multiaccount-plugin), with its
rules, tests and releases. The [custom client plugin](https://github.com/citizenkanecroissant/jagex-launcher-custom-client-plugin) is an example of one that
[asks questions](#a-plugin-with-questions) and has no rules of its own.

### Build and try it

The engine is not in a public Maven repository: [build it](#quick-start) first. In the `pom.xml` of the plugin:

```xml
<properties>
  <maven.compiler.release>11</maven.compiler.release>
</properties>
<dependencies>
  <dependency>
    <groupId>better.jagexlauncher</groupId>
    <artifactId>launcher-patcher</artifactId>
    <version>0.0.7</version>
    <scope>provided</scope>
  </dependency>
</dependencies>
<build>
  <plugins>
    <plugin>
      <artifactId>maven-jar-plugin</artifactId>
      <configuration>
        <archive>
          <manifestEntries>
            <Implementation-Version>${project.version}</Implementation-Version>
            <Plugin-Id>hello</Plugin-Id>
            <Plugin-Name>Hello</Plugin-Name>
            <Plugin-Description>Says hello in the launcher</Plugin-Description>
          </manifestEntries>
        </archive>
      </configuration>
    </plugin>
  </plugins>
</build>
```

Build it for Java 11, which the installer brings, and do not pack the engine into the jar. This tests whether it fits the newest
launcher, and changes nothing:

```powershell
java -cp "<the engine's jar>;<the plugin's jar>" better.jagexlauncher.launcher.LauncherPatcher checkPlugins production
```

Then [try it with the installer](#try-plugins-on-your-own-pc). Players can use a plugin without a release in the same way: its jar
goes in a folder `plugins` next to the installer. For updates of a plugin, see
[Make a release](docs/RULESET_RELEASE.md#4-make-a-release).

### The manifest of the jar

The engine uses `Implementation-Version` to keep the newest version. The installer shows the others, because it does not run the
code of a jar before the user chooses it:

| In the manifest | |
|---|---|
| `Implementation-Version` | The version, as `x.y.z` |
| `Plugin-Id` | The same as `id()`; another one is refused |
| `Plugin-Name`, `Plugin-Description` | Shown in the list. Without a name it shows the name of the file |
| `Plugin-Add-Again` | Only for a plugin that can be installed more than once: one sentence that says what adding it again does. Without it, it can be installed once |

For a plugin in `plugins.json` the list comes from there, with `addAgain` for the last one. Give both the same text.

### A plugin with questions

Some plugins need something from the user, such as a file. They say what, and the installer asks it. The installer and the engine
do not know what the answers are for.

1. `questions()` gives the questions: a file, a folder, a text, yes or no, or a choice, each with a key that never changes. The
   installer shows them on one page, so ask no more than about five.
2. `check()` says what is wrong with the answers, in words for the user.
3. `configure()` makes the component for these answers, with an id of its own. With `Plugin-Add-Again` in its manifest, the
   plugin can be installed more than once.
4. `prepare()` of that component makes its files, in the folder that it gets.

The engine keeps the answers and a copy of a chosen file. It uses them again for a new version of the plugin, and deletes them
when the component is removed. A new version with a new required question waits until the user runs the installer.

### The client's identity

The engine has no client id or label of its own. A component has them in its jar. For `launch`, `patch` and `install` they come
from a `launcher-patcher.properties` beside the engine jar, with `client.id` and `client.label`;
`-Dbetterjagexlauncher.client.id` and `-Dbetterjagexlauncher.client.label` override it.

## Commands

With the engine and Java of the installer, on the launcher of this PC:

```powershell
cd "$env:LOCALAPPDATA\Better Jagex Launcher\engine"
.\jre\bin\java.exe -cp "*" better.jagexlauncher.launcher.LauncherPatcher component list
```

The `*` stands for all jars in the folder. A plugin that is not installed yet must be there too.

| Command | What it does |
|---|---|
| `component list` | Lists the components and whether they are installed |
| `component add <id>` | **Changes the launcher:** adds a component |
| `component remove <id>` | **Changes the launcher:** removes a component |
| `component choices`, `questions`, `check`, `install`, `uninstall`, `refresh`, `uninstallAll` | What the installer runs; see `PluginSetup` |
| `launch <dir> [arguments]` | Starts the launcher. **May change it:** adds installed components again if they are gone. `--dry-run` only reports |
| `verify <exe>` | Reports the client list |
| `checkRules <exe> [ruleset]` | Tests a ruleset; exit code 0 means it fits |
| `checkPlugins <exe>` | Tests whether all plugins on the classpath fit a launcher. Changes nothing |
| `dump <exe> <dir>` | Decrypts the launcher's files into a folder |
| `repack <dir> <exe> <new exe>` | Encrypts a folder into a new launcher |
| `patch <exe> <dir> [id] [label]` | **Changes the launcher:** adds a client once, without a backup or records |
| `install <exe> <dir> [id] [label]` | As `patch`, but leaves a launcher that has the client alone |
| `publishComponent`, `publishRule`, `newSigningKey` | For [releases](docs/RULESET_RELEASE.md#4-make-a-release) |
| `selfUpdate [jar]` | Updates the engine jar from the [ruleset channel](#the-ruleset-channel) |

For `verify`, `checkRules`, `checkPlugins`, `dump` and `repack`, `<exe>` can be `installed`, the launcher on this PC, or a
channel such as `production`; see [Developer tasks](#developer-tasks).

The launcher itself runs these; [`UPDATE_FLOW.md`](docs/UPDATE_FLOW.md) explains when:

| Command | What it does |
|---|---|
| `fetchUpdates` | Downloads newer versions |
| `prepareUpdate <...>` | Makes the new launcher, with the components in it, beside the old one |
| `swapUpdate <...>` | Puts that launcher in place when the old one has closed. `prepareUpdate` starts it |
| `reapply <exe>` | Adds all installed components to a new launcher, when `prepareUpdate` was not possible |
| `checkUpdates <exe>` | Runs while the launcher is open. Looks for newer versions every 10 minutes, downloads them at once, and adds them when the launcher closes |

| Option | What it does |
|---|---|
| `-Dbetterjagexlauncher.exe=<exe>` | Another launcher for `component` and `launch` |
| `-Dbetterjagexlauncher.installDir=<dir>` | Another folder for the records |
| `-Dbetterjagexlauncher.clientDir=<dir>` | The client's folder, for `component add`; by default `%LOCALAPPDATA%\<label>` |
| `-Dbetterjagexlauncher.rulesDir=<dir>` | Read the engine's rulesets from a folder instead of the jar |
| `-Dbetterjagexlauncher.noLaunch=true` | `launch` does everything except start the launcher |
| `--offline`, after the command | No downloads of newer versions and rulesets |
| `--ruleset=<name>`, after the command | `patch`, `install` and `checkRules` use only this ruleset. For `checkRules` it can be a file |

Use the first two to try something on a copy of the launcher.

## Developer tasks

Run these from the repo root. In PowerShell, quote an option that has a space or a dot in it.

| `.\mvnw.cmd ...` | What it does |
|---|---|
| `verify` | The build with all tests: the unit tests, `checkRulesLauncher`, `renamedPageCheck`, `suggestRulesCheck` and `launcherMatrices`. `-DskipLauncherTests`: only the unit tests |
| `verify -Pjava11 "-Djava11.home=<dir>"` | The same, and `java11Check` |
| `compile exec:exec@checkRulesLauncher` | Tests the engine's rules on the launcher. `-Druleset=<file>`: another ruleset |
| `test-compile exec:exec@suggestRules` | When a new launcher breaks rules: [suggests other ones](docs/RULESET_RELEASE.md#let-the-tool-suggest-a-fix) |
| `test-compile exec:exec@renamedPageCheck` | Tests the engine's rules on pages in which all short names are changed, as a new launcher version can have |
| `test-compile exec:exec@containerMatrix` | Adds, starts and removes components on a copy of the launcher in `target/matrix` |
| `package exec:exec@updateMatrix` | Plays an update on a copy of the launcher in `target/update-matrix` and checks that the plugins come back |
| `package exec:exec@downloadMatrix` | The same with a server on this PC that has new versions: good, broken, stalled and forged ones. In `target/download-matrix` |
| `package exec:exec@launcherMatrices` | The three above, at the same time if the PC has 6 processors or more |
| `compile exec:exec@java11Check "-Djava11.home=<dir>"` | The tests of signatures and downloads on a JDK 11, the Java that clients bring |
| `compile exec:exec@verifyLauncher` | Reports the launcher's client list |
| `compile exec:exec@dumpDatastore` | Decrypts the launcher's files into `target/datastore`. `-DdatastoreDir=<dir>` |
| `compile exec:exec@repackDatastore` | Encrypts that folder into `target/JagexLauncher.repacked.exe`. `-DrepackedExe=<exe>` |
| `test-compile exec:exec@closureParseCheck` | Parses the page from `dumpDatastore` with Closure Compiler. `-Dbundle=<file>` |
| `test-compile exec:exec@astParseCheck` | The same with Rhino, which does not know the page's modern syntax: expected to fail |
| `compile exec:exec@containerDryRun -DclientId=<id>` | Reports what the next task would do. `-DclientLabel`, `-DinstallDir` |
| `compile exec:exec@launchLauncher -DclientId=<id>` | Runs `launch`. **May change the installed launcher** |

`"-Dengine.java=<java.exe>"` sets the Java that runs the engine in `updateMatrix`, `downloadMatrix` and `launcherMatrices`.

`verifyLauncher`, `containerDryRun` and `launchLauncher` use the launcher on this PC. All others use the **newest stock
launcher**, which is downloaded from Jagex's update server if it is not on the PC yet. For another one, add `-Dexe=`. This does not
work for `containerDryRun` and `launchLauncher`, nor for `suggestRules`, which has
[options of its own](docs/RULESET_RELEASE.md#let-the-tool-suggest-a-fix):

| `-Dexe=` | Launcher |
|---|---|
| `production` | The current one; this is the default |
| `production-last` | The one before |
| `staging`, `pre-release` | What Jagex has there; it can be older |
| `installed` | The one on this PC. If it was changed, the matrices use a stock `*-backup` next to it |
| `"-Dexe=C:\path\to\JagexLauncher.exe"` | That file |

Each version is downloaded once (less than 20 MB) and kept in `.jagex-launcher-tests` in your user folder. Without internet, the
last one is used. The download must have a valid signature of Jagex. **Never put a launcher in Git, a release, an artifact or
GitHub's cache:** it is Jagex's.

## The installer

`BetterJagexLauncherSetup.exe` is one installer for all plugins. It shows them in a checklist: ticking one installs it, unticking
one removes it. It asks what a plugin [needs to know](#a-plugin-with-questions). It brings the engine and Java 11, needs no
administrator rights, and has no plugin in it.

```powershell
.\mvnw.cmd verify -DskipTests -PbuildInstaller
```

This makes `target\installer\BetterJagexLauncherSetup.exe`. It needs Inno Setup 6 (`winget install -e --id JRSoftware.InnoSetup`);
`-Discc=<path>` for another place. It also needs JDK 11, in the variable `JAVA_HOME_11_X64` or `-Djava11.home=<path>`.
`-PbuildInstaller,testInstaller` makes a test build, and runs it on copies of the launcher. Every [release](#releases) of the
engine has the installer.

| Where plugins come from | |
|---|---|
| The list | [`plugins.json`](src/main/resources/plugins.json): `id`, `name`, `description`, `addAgain` (only when it can be installed more than once), `url` (the address of the plugin's manifest) and `key` (its public key; leave it out when it is the engine's). A release puts it in the engine's signed manifest, so a new plugin needs an engine release, not a new installer |
| The plugin | The newest version from its own releases. The installer checks the signature, the address and the checksum. After that, the launcher's update keeps it up to date |
| A folder `plugins` next to the installer | Plugin jars without a release, for tests. The list says that nobody checked them, and their code only runs when you tick them |

The installer's list has two parts: what is installed, and what can be added. A plugin that is installed is only in the second part
when it can be added again, or when the folder has another file of it.

After every run, the launcher has the engine of this installer, also when no plugin changed. An older installer never replaces a
newer engine.

Before the first release of the engine, or without `channel.signingKey`, there is no list, only that folder. The installer then says
that it cannot download the list.

### Try plugins on your own PC

Nothing has to be turned on for this: the installer always looks in the folder `plugins` next to it, also when there is a list.
**It changes your installed launcher.** To undo that, uninstall "Better Jagex Launcher" in Windows' installed apps.

1. In this repo, build the engine and the installer. This also puts the engine in your local Maven repository, where the plugins
   find it.

   ```powershell
   .\mvnw.cmd clean install -PbuildInstaller "-Djava11.home=<folder of JDK 11>"
   ```

2. In the repo of each plugin that you want to try, build its jar:

   ```powershell
   .\mvnw.cmd clean verify
   ```

3. Make a folder `target\installer\plugins` in this repo, and copy the plugins' jars from their `target` folders to it. The next
   `clean` deletes it.
4. Run `target\installer\BetterJagexLauncherSetup.exe` and tick the plugins.

Did only a plugin change? Then skip the first step. The installer has no plugin in it, so it only has to be built again when the
engine or the installer changed. Use branches that belong together in all repos.

### What it installs

| Installed | Where |
|---|---|
| The engine and its Java | `%LOCALAPPDATA%\Better Jagex Launcher`, or `%ProgramData%\Better Jagex Launcher` when the user name has letters with which Java does not run |
| The files of plugins with questions, such as clients | `plugins` in that folder |
| The plugins and the records of the engine | See [Components](#components) |

Uninstalling it in Windows' installed apps removes all plugins that it installed. What came with an installer of its own stays.

The installer plays music, with buttons to mute it and for the next song. Without windows (`/VERYSILENT`) there is none.

For scripts: `/VERYSILENT /PLUGINS=mca,other` installs these and removes the others. Without `/PLUGINS`, the installed ones get
their newest version. `/ANSWERS=<file>` answers the questions of a new one: lines with the key, a tab and the answer. The exit
code is 1 when a plugin failed or is not there; `/LOG=<file>` says why.

## Project layout

```
src/main/java/better/jagexlauncher/launcher/
  LauncherPatcher        the command line
  core/                  what the engine does
    ComponentProvider    what a plugin implements
    ComponentManager     adds and removes components
    PluginSetup          what the installer asks the engine
    UpdateStep           adds our steps to the launcher's own update
    FetchUpdates, PrepareUpdate, SwapUpdate, Reapply, CheckUpdates  what those steps run
    Metafile             Jagex's list of the files of a launcher version
    Notices              tells the player that a plugin waits for a fix
    OtherEngine          lets a newer engine do the work, and undoes it when that fails
    Rulesets             chooses the ruleset for a component
    Container            the launch command
    Datastore            finds, decrypts and encrypts the launcher's files
    RuleEngine, Rule     applies a ruleset
    PatchOps             the work behind the other commands
    LauncherSource       downloads a stock launcher, for our tests
  core/channel/          downloads, signatures and releases
  core/spa/              applies a ruleset for patch and install
src/main/innosetup/      the installer for players, with its icon and music
src/main/native/         container-launcher.exe, which runs `launch`. The installer does not use it
src/main/resources/      default settings, the engine's own rulesets and script, and plugins.json: what the installer offers
src/main/scripts/        release.sh, which makes the draft releases of the engine and the plugins, and tested-launcher.sh
src/test/                unit tests, and the programs behind the developer tasks
.github/workflows/       what GitHub builds, tests and releases
docs/                    the documents listed at the top
pom.xml                  the build and the developer tasks
```

Everything that is generated goes to `target`, except `container-launcher.exe`. After changing its source, run
`src\main\native\build-stub.cmd` (needs Visual Studio Build Tools or MinGW) and copy the result from `target\native` over it.

## When the Jagex Launcher updates

The launcher's update replaces its exe, and with it everything that was added. So the engine adds steps of its own to that
update. While the launcher shows its update screen, they download newer versions and make the new launcher with all installed
components in it. The launcher then closes and the new one opens. If that is not possible, the launcher updates in its own way,
and another step adds the components. [`UPDATE_FLOW.md`](docs/UPDATE_FLOW.md) describes all of it.

When a rule of a plugin does not fit the new launcher, the launcher starts without that plugin and tells the player.
[`RULESET_RELEASE.md`](docs/RULESET_RELEASE.md) describes how to fix and release the ruleset.

Newer versions come from `channel.url` in [`launcher-patcher.properties`](src/main/resources/launcher-patcher.properties), and are
only accepted with a signature that fits `channel.signingKey`. While that key is empty, nothing is downloaded. Each plugin has an
address and a key of its own.

## Releases

The version is `version` in `pom.xml`. Two workflows, started by hand on GitHub, make signed draft releases: `release` of the
engine and [the installer](#the-installer), and `release-ruleset` of only its ruleset. See
[Make a release](docs/RULESET_RELEASE.md#4-make-a-release).

## The ruleset channel

The commands `patch`, `install` and `selfUpdate` also use `channel.url`, in their own way. Components do not use this part.

- Everything comes over HTTPS and must match the checksum in the manifest. Without a checksum it is refused.
- A manifest without a valid signature is refused. Only for tests it can do without `channel.signingKey`: when the address is given
  as an option.
- `patch` and `install` try the released rulesets for this launcher or for every launcher, newest first, then the last
  released one that worked, then the engine's own. A channel that cannot be reached never stops them.
- Downloads are kept in `.betterjagexlauncher\patch-channel` in the user's folder, and the manifest is used for 6 hours
  (`channel.cacheDir`, `channel.ttlHours`).
- When `channel.telemetryUrl` is set and no ruleset fits, they report the time, the checksum of the page, the engine's version
  and the errors to that address. It is empty by default: nothing is reported.

## Continuous integration

[`CONTRIBUTING.md`](CONTRIBUTING.md#when-github-builds) describes when GitHub builds what.

| Workflow | When | What it does |
|---|---|---|
| `build.yml` | Pull requests and `main`, unless only texts (`.md`) changed, or by hand | Builds the engine and the installer, and runs all tests on the current launcher, those of signatures and downloads also on Java 11 |
| `new-launcher.yml` | Every 15 minutes (every six hours in a private repository), when the workflow itself changes, or by hand | Looks for a new launcher and runs all tests on it |
| `release.yml` | By hand | Tests on the current and the previous launcher, and makes a signed draft release of the engine and the installer |
| `release-ruleset.yml` | By hand | The same with only a ruleset |

`new-launcher.yml` tests `production` and `production-last`, and `staging` and `pre-release` when those are newer. Unless it is
started by hand, it skips launchers that it tested with the same code before; a failed test is repeated every six hours. With the
Actions secret `DISCORD_WEBHOOK_URL`, it reports a failure of a scheduled run in Discord.

GitHub's machines sometimes give a program hardly any processor time for half a minute. `BETTERJAGEXLAUNCHER_TIME_FACTOR: 3` makes
all time limits of the engine's programs three times longer there. Without it, they are as in
[`UPDATE_FLOW.md`](docs/UPDATE_FLOW.md).

## Troubleshooting

- **"no client identity configured"**: `launch`, `patch` and `install` need a client; see
  [The client's identity](#the-clients-identity). For a developer task, pass `-DclientId=<id>`.
- **"Jagex Launcher not found"**: install it, or pass its path as described above.
- **"there is no known stock copy"**: the launcher was changed by something else. Reinstall it.
- **"another program is changing the launcher"**: an installer or an update is busy. Try again in a minute.
- **"AES-GCM tag mismatch"**: the engine cannot decrypt this launcher. Nothing was written. `Datastore` needs to be updated;
  [`LAUNCHER_ANALYSIS.md`](docs/LAUNCHER_ANALYSIS.md#the-encrypted-zip) describes the format.

## Report a problem

Open an issue on GitHub. Say which launcher version you have and what you did, and add the lines of the log that are about it.
**Never post session values (`JX_...`), account ids, or screenshots and logs that show them:** they give access to an account.

## Licence

The [Unlicense](LICENSE): do with it what you want. It does not cover what is not ours:

- `mvnw` and `mvnw.cmd` come from Apache Maven, under the Apache License 2.0.
- `container-launcher.exe` contains Microsoft's C runtime.
- The gnome in the installer's icon, `icon.ico`, is a character of Jagex.
- The installer's music is by Ian Taylor, from RuneScape: see its [credits](src/main/innosetup/music/CREDITS.md).
- The Jagex Launcher belongs to Jagex, also the short pieces of it that the rules, tests and documents quote.

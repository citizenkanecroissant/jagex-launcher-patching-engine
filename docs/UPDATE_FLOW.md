# How the launcher updates, and where we fit in

The Jagex Launcher updates itself. The engine changes none of its steps; it adds its own, and a message on the update screen. So
all installed plugins are still there after an update, and the player does nothing.

Grey is the launcher's own and green is ours.

- [The whole update](#the-whole-update)
- [Our steps](#our-steps)
- [Downloading: `fetchComponents`](#downloading-fetchcomponents)
- [Making the new launcher: `prepareComponents`](#making-the-new-launcher-preparecomponents)
- [Replacing the files: `swapUpdate`](#replacing-the-files-swapupdate)
- [The launcher's own way: `applyComponents`](#the-launchers-own-way-applycomponents)
- [Adding the plugins](#adding-the-plugins)
- [When a fix comes later: `checkComponents`](#when-a-fix-comes-later-checkcomponents)
- [What the player sees](#what-the-player-sees)
  - [The versions on the update screen](#the-versions-on-the-update-screen)
  - [The card about our own update](#the-card-about-our-own-update)
- [Limits](#limits)
- [Where to look when something is wrong](#where-to-look-when-something-is-wrong)

## The whole update

```mermaid
flowchart TD
    start(["The player starts the Jagex Launcher"]) --> check{"New launcher version?"}
    check -- No --> play(["The launcher opens"])

    check -- Yes --> screen
    subgraph A ["The running launcher, with its update screen"]
        screen["The update screen, with our message on it"] --> fetch["fetchComponents: download newer rulesets, plugins and engine"]
        fetch --> download["updateDownload: download the new launcher"]
        download --> prepare["prepareComponents: make the new launcher, with the plugins in it, beside the old one"]
        prepare --> ready{"closeForComponents: is it ready?"}
    end

    ready -- Yes --> swap
    subgraph B ["No window"]
        swap["The launcher closes. swapUpdate replaces the files and starts the new launcher"]
    end
    swap --> done(["The new launcher opens, with the plugins"])

    ready -- No --> copy
    subgraph C ["The launcher's own way"]
        copy["updateCopyHost, updateRestart: close, and start a temporary copy"] --> replace["applyUpdate: replace the files. The new launcher is stock, so without plugins"]
        replace --> ours["applyComponents: add the plugins"]
        ours --> relaunch["applyRelaunch: start the new launcher"]
    end
    relaunch --> done
    swap -- "It fails: everything goes back" --> start

    classDef launcher fill:#e4e4e4,stroke:#777,color:#111
    classDef added fill:#bfe8c5,stroke:#2f7d3b,color:#111
    class start,check,play,screen,download,copy,replace,relaunch,done launcher
    class fetch,prepare,ready,swap,ours added
    style A fill:#f7f7f7,stroke:#999,color:#111
    style B fill:#f7f7f7,stroke:#999,color:#111
    style C fill:#f7f7f7,stroke:#999,color:#111
```

There are two safety nets. If the new launcher cannot be made, the launcher updates in its own way. If the files cannot be
replaced, they all go back, and the old launcher starts and then updates in its own way.

## Our steps

The update is described in `selfupdate.yaml`, one of the files inside the launcher. The update runs the file of the **old**
launcher, the one that we changed. So `UpdateStep` adds the steps to every launcher that the engine changes, for its next update.

| Step | Where | What it runs | At most |
|---|---|---|---|
| `fetchComponents` | Before `updateDownload` | `fetchUpdates` | 20 seconds |
| `prepareComponents` | After `updateDownload` | `prepareUpdate`, which starts `swapUpdate` | 60 seconds |
| `closeForComponents` | Right after that | Nothing: it closes the launcher when the new one is ready | |
| `applyComponents` | Between `applyUpdate` and `applyRelaunch` | `reapply` | 60 seconds |
| `checkComponents` | When the launcher looks for its own updates | `checkUpdates` | The launcher does not wait |

- The launcher waits for the others (`waitForExit`), but ignores it when they fail (`ignoreError`). So the launcher's own update
  always finishes, even without Java or the engine.
- The steps run the engine's own copy, `components\launcher-patcher-<version>.jar`, with the Java that the installer brought or
  that is in a client's folder, or else the Java on the PC.
- They run without administrator rights, also when the launcher's update has them. Any program of the player can change our
  folder, so running it as administrator would be a security hole.
- The steps go in first, on their own, and stay in the launcher when no plugin fits. The next update then tries again.
- When the launcher closes, its page asks the player what to do, except after a step with `updateRestart` in its name. That is why
  `closeForComponents` closes it through a step named `updateRestartForComponents`.

## Downloading: `fetchComponents`

The engine looks at its own address and at that of every installed plugin, all at the same time. A plugin names its own address
and key. An address without a [public key](RULESET_RELEASE.md#the-signing-key) is skipped. The new version of a plugin gets the
same answers to its questions; one that asks something new waits.

Each address has a manifest: a signed list of the newest version of everything. What is newer goes to `components\pending` and
`components\channel`. Nothing that is in use changes.

- A manifest without a valid signature, or a file with the wrong checksum, is refused.
- A manifest for another address, or one that is older than the one that is here, is refused too.
- All rulesets in the manifest are downloaded, for every launcher version.
- What has arrived after 20 seconds is used.

[What is in a release](RULESET_RELEASE.md#what-is-in-a-release) describes the manifest.

## Making the new launcher: `prepareComponents`

All pieces of the new version are on the PC now. This step makes the changed files from them in the folder `components-next` in
the launcher's folder, and [adds the plugins](#adding-the-plugins) to the new `JagexLauncher.exe`. It works on a copy of our own
records there, so nothing that is in use changes. Then it starts `swapUpdate`, which tells the launcher to close.

- Every piece must have the checksum in Jagex's list of files, and that list the checksum that the launcher gives.
- The launcher's folder must be writable, and no installer may be busy.
- If anything is wrong, the launcher goes on in its own way.

## Replacing the files: `swapUpdate`

This waits until the launcher has closed, and has no window. After 5 seconds it stops what still runs of the launcher; the
launcher's own update does that too. The files are moved, not copied, so replacing them is quick. `JagexLauncher.exe` comes last,
in one move, so there is a whole one at every moment. With closing and starting, there is no window for about 5 seconds on a slow
PC.

- When a file stays in use, or anything else fails, all files and our records go back and the old launcher starts. It then
  updates again, and the file `swap-tried` makes it do that in its own way.
- When the launcher itself does not close within 30 seconds, nothing changes.
- When the PC is switched off halfway, nothing can be put back. `JagexLauncher.exe` is then still the old one, and at the next
  start it updates in its own way, which checks every file.

## The launcher's own way: `applyComponents`

The launcher starts a temporary copy of itself, which replaces the files. The new launcher is then stock, and `applyComponents`
adds the plugins before it starts. The small window ("Please wait while an update is applied") is part of the launcher and
cannot be hidden. It only stays away when we replace the files.

## Adding the plugins

`prepareComponents` and `applyComponents` do this in the same way.

```mermaid
flowchart TD
    begin(["prepareComponents or applyComponents"]) --> java{"Are Java and the engine there?"}
    java -- No --> stock
    java -- Yes --> engine{"Was a newer engine downloaded?"}
    engine -- Yes --> try["Start it. It does everything below"]
    try --> worked{"Did that work?"}
    worked -- Yes --> finish
    worked -- "No, or it took 30 seconds" --> restore["Put everything back as it was"]
    restore --> step
    engine -- No --> step["Add our steps and message to the new launcher, for the next update"]
    step --> next{"Another installed plugin?"}
    next -- Yes --> newer{"Does the downloaded version fit, with one of the rulesets?"}
    newer -- Yes --> add["Add it. It replaces the current version"]
    newer -- "No, or there is none" --> fits{"Does the current version fit, with one of the rulesets?"}
    fits -- Yes --> keep["Add it"]
    fits -- No --> skip["Leave it out, write why in update.log, and add a notification for the player"]
    add --> next
    keep --> next
    skip --> next
    next -- No --> finish(["Launcher with every plugin that fits"])
    stock(["Stock launcher, without plugins"])
    finish --> relaunch["The new launcher starts"]
    stock --> relaunch

    classDef launcher fill:#e4e4e4,stroke:#777,color:#111
    classDef added fill:#bfe8c5,stroke:#2f7d3b,color:#111
    class relaunch,stock launcher
    class begin,java,engine,try,worked,restore,step,next,newer,add,fits,keep,skip,finish added
```

- **Rulesets** are tried in this order: the released ones for this launcher or for every launcher, newest first (with the same
  version, the one for exactly this launcher first); then the last released one that worked; then the one in the plugin. The first
  one that fits completely is used. If there is none, it is the first one that fits without some of its
  [features](RULESET_RELEASE.md#writing-rules-that-last). Released ones that are not newer than the one in the plugin, or that
  need a newer plugin, are skipped.
- **Clients without rules of their own** (`engineRules()`) use the released rulesets of the engine. So one release repairs all of
  them.
- **A plugin that does not fit** does not keep the others out. It stays recorded as installed, so the engine keeps trying.
- **A downloaded version** replaces the current one only after it was added successfully. So there is always one that worked.
- **A new engine** has another file name, because Windows does not allow replacing a jar that is running. It takes over in the
  same update, so a plugin that needs it can arrive at the same time. When not all plugins fit with it, the current engine tries
  too, and the better result is kept.
- **When an installer runs at the same moment,** one waits for the other (`ComponentLock`).

## When a fix comes later: `checkComponents`

A new plugin or engine does not have to wait for the next launcher update. The launcher starts `checkUpdates` when it opens, and
does not wait for it. It runs in the background, without a window, until the launcher closes. It needs about 60 MB of memory and
almost no processor time.

```mermaid
flowchart TD
    open(["The launcher opens, or is open for another hour"]) --> busy{"Is checkUpdates running already?"}
    busy -- Yes --> stop(["Stop"])
    busy -- No --> due{"Was the last check 10 minutes ago?"}
    due -- Yes --> download["Download what is newer"]
    due -- No --> something
    download --> something{"Is there something newer that was not tried on this launcher yet?"}
    something -- Yes --> card["Show the card Update ready"]
    something -- No --> closed
    card --> closed{"Does the player close the launcher?"}
    closed -- "Not in these 10 minutes" --> due
    closed -- "The launcher updates itself, or an installer runs" --> stop
    closed -- "Yes, and there is nothing new" --> stop
    closed -- "Yes, and there is something new" --> rebuild["Do the same as applyComponents, starting from the stock launcher in backup"]
    rebuild --> back(["The next start has the fix, and shows the card Updated"])

    classDef launcher fill:#e4e4e4,stroke:#777,color:#111
    classDef added fill:#bfe8c5,stroke:#2f7d3b,color:#111
    class open launcher
    class busy,stop,due,download,something,card,closed,rebuild,back added
```

- It waits because Windows does not allow replacing an exe that runs.
- A download that failed is tried again after 10 minutes.
- The time of the last complete check is that of the file `components\last-check`. Without that file, it checks at once.
- When something newer is released while the first one still waits, the newest one is installed.
- The launcher starts `checkUpdates` again every hour. That one stops at once when the first one is still there.
- When we are not allowed to change the launcher, it checks once and stops.

## What the player sees

Everything is on the launcher's own screens. The engine never opens a window.

| Moment | What there is to see |
|---|---|
| The launcher installs an update | Its own update screen, with the [versions](#the-versions-on-the-update-screen) and what is happening now |
| The files are replaced | Nothing, for a moment. In the launcher's own way: its small window |
| The new launcher starts | Everything is there |
| A plugin does not fit | One of the launcher's own notifications, at every start until the plugin is back. There is no message when it works again |
| The background check finds something | A [card](#the-card-about-our-own-update) in the corner of the launcher: once when it is ready, and once at the next start after it was installed |
| The background check finds nothing | Nothing |

### The versions on the update screen

What is happening now is above the launcher's progress bar. At the bottom of the screen is a list of the launcher, every installed
plugin and the engine. An arrow means that something gets a new version. For example:

| | | | |
|---|---|---|---|
| spinner | Jagex Launcher | 3.4.0 → 3.5.1 | |
| ✓ | Multi-Account | 0.0.1 | tested with launcher 3.5.1 |
| ✓ | Plugin engine | 0.0.5 | tested with launcher 3.5.1 |

The icon in front of each row is its `state` in `update-screen.json`:

| Icon | `state` | Plugins and engine | Jagex Launcher |
|---|---|---|---|
| Grey question mark | `checking` | We ask its address for a newer version | |
| Spinner | `downloading` | The new version, or a ruleset from the same address, is being downloaded | The launcher downloads its new version |
| Green check mark | `ok` | There is nothing newer, or it was downloaded. Later: it works with the new launcher | Its new version was downloaded |
| Red cross | `failed` | The address could not be reached, or a download failed, was refused or took too long. Later: it does not work with the new launcher | |
| None | empty | It has no address, so nothing is checked | Our own downloads come first |

- `fetchComponents` sets the first states. At its end, also after 20 seconds, what is still busy becomes a cross.
- `prepareComponents` first ends what is still busy, for when `fetchComponents` was stopped. When the new launcher is made, every
  plugin and the engine get a check mark or a cross, also those without an address. A downloaded engine that did not work gets a
  cross too, because the current one was used.
- Every step and every icon stays for at least half a second (`UpdateScreen.MIN_MILLIS`), because most are over sooner than anybody
  can see. Plugins do not wait for each other. The results at the end stay for two seconds (`RESULT_MILLIS`), to read them.
  Together this adds about four seconds to an update.
- The icons differ in shape, not only in colour, and have a label for screen readers. The spinner stands still when Windows is set
  to show no animations.
- Our programs write this to `components\update-screen.json` (`UpdateScreen`). The page reads that file all the time
  (`spa/update-screen.js`). It reads the new version of the launcher from the list of files that the launcher downloads.
- "Tested with" comes from `Tested-Launcher` in the manifest of each jar. The release workflow fills it in when all tests have
  passed on that launcher, so a jar that you build yourself shows nothing there. It is only information: whether a plugin fits
  is always tried. When that is known, the text of a plugin becomes "works with" or "does not work with ... yet", just before the
  launcher closes.
- When the page cannot read the file, the screen only says that the plugins are updated too.

### The card about our own update

An update of only the engine or a plugin does not use the launcher's update screen: that is only there when Jagex releases a new
launcher. Such an update shows a card at the bottom left of the launcher, with the same rows, icons and arrows as the update screen.

| Card | When | How long |
|---|---|---|
| **Update ready** | Something newer was downloaded, and it is installed when the launcher closes | Until the player closes the card or the launcher |
| **Updated** | At the next start | 20 seconds, or until the player closes it. It does not come back |

- On **Updated**, a red cross means that the new version was not installed and the old one still works, or that the plugin does not
  work with this launcher yet. The text next to it says which.
- When only a ruleset is new, there is no arrow, because the version stays the same. The row then says "a fix was downloaded", and
  later "the fix is installed".
- There is no card when nothing was installed. The first card disappears when the launcher's own update or an installer comes first.
- `CheckUpdates` writes the card to `components\update-notice.json` (`UpdateNotice`). The page looks at that file every second
  (`spa/update-screen.js`), and deletes it after it has shown **Updated**.
- The card is part of the page that the engine makes, so an update to the first engine that has it does not show one yet.

## Limits

- **Java.** The steps have the full path of the Java that was found when a plugin was added or the launcher last updated. If that
  Java is gone, the next launcher update removes the plugins until the installer runs again. The installer brings its own Java, so
  this only happens when its folder is damaged, or when plugins were added without it.
- **A launcher folder that the player cannot write to.** The launcher then updates as administrator, our steps do not, and the
  plugins are gone afterwards. By default the folder is writable for everyone.
- **Renamed steps.** If Jagex renames `applyRelaunch`, no step can be added and the next update removes the plugins. If it renames
  another step that ours go next to, only that part is missing. The engine says so, and `updateMatrix` or `downloadMatrix` fails.
- **The client itself**, such as the jar that a player chose, is not updated by this; only its plugin is.

## Where to look when something is wrong

| File | What is in it |
|---|---|
| `%LOCALAPPDATA%\Jagex Launcher\components\update.log` | What our steps did in the last update, and after a later fix, per plugin |
| `%LOCALAPPDATA%\Jagex Launcher\components\check.log` | When `checkUpdates` looked for something newer, and what was downloaded |
| `%LOCALAPPDATA%\Jagex Launcher\logs\*.selfupdate.log` | The launcher's own log of its own way. Search for `applyComponents` |

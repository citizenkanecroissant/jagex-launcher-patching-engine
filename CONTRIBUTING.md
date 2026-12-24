# How we work

This is the same for the engine, multi-account and the custom client plugin. [Writing a plugin](README.md#writing-a-plugin) describes how to make a plugin of
your own.

## From a change to `main`

`main` always works. Nobody commits to it directly.

1. Make a branch from `main`, in a fork if you cannot push here. When a change needs the engine and a plugin, use **the same branch
   name** in them: the plugin is then built with that branch of the engine. This does not work from a fork.
2. Test on your PC. GitHub does not build the branch yet.

   ```powershell
   .\mvnw.cmd verify
   .\mvnw.cmd verify -Dexe=production-last
   ```

   In the custom client plugin, that option is `-DtestLauncher=production-last`.

   After a change in the engine, run `.\mvnw.cmd clean install` there, and then `verify` in the plugins. A pull request of the
   engine does not build them.
3. Push the branch and open a pull request to `main`. GitHub builds it, and again after every push to it.
4. Merge when the build is green, **the engine first**: the `main` of a plugin is built with the `main` of the engine.
5. GitHub builds `main` once more. Delete the branch.

## When GitHub builds

| What happens | Does GitHub build? |
|---|---|
| A push to a branch without a pull request | No |
| A pull request is opened, or gets new commits | Yes |
| Something is merged into `main` | Yes |
| Only texts (`.md`) changed | No |
| By hand: Actions, `build`, *Run workflow*, choose a branch | Yes, any branch |

A newer push stops the build of the one before. `new-launcher` also runs by itself, to test on new launchers; see
[Continuous integration](README.md#continuous-integration).

## From `main` to a release

A merge never releases anything. Somebody raises the version, starts a workflow by hand and publishes the draft that it makes; see
[Make a release](docs/RULESET_RELEASE.md#4-make-a-release).

## What never goes into Git

- **A launcher of Jagex**, or files out of it. Also not in a release, an artifact or GitHub's cache. The tests download it.
- **The private signing key**, tokens and passwords.
- **Session values** (`JX_...`) and logs or screenshots that show them: they give access to an account.

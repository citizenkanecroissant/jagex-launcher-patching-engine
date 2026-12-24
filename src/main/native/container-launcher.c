/*
 * container-launcher.c -- opens the Jagex Launcher through the engine.
 *
 * Tiny native exe that can be started directly. It finds, beside itself:
 *   jre\bin\javaw.exe          the bundled runtime
 *   launcher-patcher.jar       the engine (and the plugin jars)
 * and runs, in that folder:
 *   javaw -cp "*" better.jagexlauncher.launcher.LauncherPatcher launch . <passthrough args...>
 * It waits for the engine, which waits for the launcher, and exits with its code.
 * Build it with build-stub.cmd.
 */
#include <windows.h>
#include <shlobj.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef UNEXPECTED
#define UNEXPECTED 0
#endif

#define PATH_LEN (MAX_PATH * 2)

static int fail(const wchar_t *text) {
    MessageBoxW(NULL, text, L"Client launcher", MB_ICONERROR);
    return 1;
}

static int missing(const wchar_t *what, const wchar_t *path) {
    wchar_t msg[PATH_LEN + 256];
    _snwprintf_s(msg, PATH_LEN + 256, _TRUNCATE,
        L"%ls not found.\nExpected: %ls\n\nRe-run the client installer to repair the installation.", what, path);
    return fail(msg);
}

/* Everything is UTF-16: the install folder holds the Windows user name, which can have any character. */
int WINAPI wWinMain(HINSTANCE hInstance, HINSTANCE hPrev, LPWSTR lpCmdLine, int nCmdShow) {
    (void)hInstance; (void)hPrev; (void)nCmdShow;

    /* 1. Our own directory. */
    wchar_t own_dir[PATH_LEN];
    DWORD len = GetModuleFileNameW(NULL, own_dir, PATH_LEN);
    if (len == 0 || len >= PATH_LEN) return fail(L"Cannot locate its own executable.");
    wchar_t *slash = wcsrchr(own_dir, L'\\');
    if (slash) *slash = 0;

    /* 2. Locate the bundled runtime + engine jar beside ourselves. */
    wchar_t javaw[PATH_LEN + 64], jar[PATH_LEN + 64];
    _snwprintf_s(javaw, PATH_LEN + 64, _TRUNCATE, L"%ls\\jre\\bin\\javaw.exe", own_dir);
    _snwprintf_s(jar, PATH_LEN + 64, _TRUNCATE, L"%ls\\launcher-patcher.jar", own_dir);
    if (GetFileAttributesW(javaw) == INVALID_FILE_ATTRIBUTES) return missing(L"Bundled runtime", javaw);
    if (GetFileAttributesW(jar) == INVALID_FILE_ATTRIBUTES) return missing(L"Engine jar", jar);

    /* 3. Build:  javaw -cp "*" better.jagexlauncher.launcher.LauncherPatcher launch . ...
     * Our folder is passed as the working directory, not spelled out in the arguments.
     * The wildcard classpath picks up launcher-patcher.jar plus any plugin jars beside it.
     * lpCmdLine is the raw command tail after the exe name. */
    wchar_t cmd[8192];
    if (_snwprintf_s(cmd, 8192, _TRUNCATE,
            L"\"%ls\" -cp \"*\" better.jagexlauncher.launcher.LauncherPatcher launch . %ls",
            javaw, lpCmdLine ? lpCmdLine : L"") < 0) {
        return fail(L"The command line is too long.");
    }

    /* 4. Hand off and WAIT (the engine waits for the launcher). */
    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    ZeroMemory(&si, sizeof(si));
    si.cb = sizeof(si);
    ZeroMemory(&pi, sizeof(pi));
    if (!CreateProcessW(NULL, cmd, NULL, NULL, FALSE, 0, NULL, own_dir, &si, &pi)) {
        wchar_t msg[PATH_LEN + 256];
        _snwprintf_s(msg, PATH_LEN + 256, _TRUNCATE,
            L"Could not start the container (error %lu).\n%ls", GetLastError(), javaw);
        return fail(msg);
    }

    WaitForSingleObject(pi.hProcess, INFINITE);
    DWORD exit_code = 1;
    if (!GetExitCodeProcess(pi.hProcess, &exit_code)) exit_code = 1;
    CloseHandle(pi.hProcess);
    CloseHandle(pi.hThread);
    return (int)exit_code;
}

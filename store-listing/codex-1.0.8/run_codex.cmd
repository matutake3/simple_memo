@echo off
rem Runs Codex on prompt.md in this folder WITHOUT its sandbox (danger-full-access).
rem Codex's Windows sandbox cannot start any command here ("setup refresh had errors"),
rem so with the sandbox on it cannot write the PNG files. Run this only if you accept that
rem Codex gets full access to this PC for the duration of the run.
cd /d "%~dp0"
"C:\Program Files\WindowsApps\OpenAI.Codex_26.1111.2228.0_x64__2p2nqsd0c76g0\app\resources\codex.exe" exec -s danger-full-access --skip-git-repo-check -C . - < prompt.md > codex_log.txt 2>&1
echo exit=%errorlevel%
dir output

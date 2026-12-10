# ---------------------------------------------------------------------
# Copies the report table from an open 1C window into the clipboard.
#
# This file is intentionally ASCII-only: Windows PowerShell 5.1 reads
# .ps1 files without a BOM as ANSI, so Cyrillic literals would be
# garbled. All user-visible text comes from the Java agent.
#
# Protocol with the Java agent (stdout, one line per result):
#   WIN:<pid>|<window title>   - list mode, one line per 1C window
#   OK:<base64 of UTF-8 text>  - copied report data
#   ERR:<message>              - failure, message is ASCII
# ---------------------------------------------------------------------

param(
    [string]$Mode = 'copy',
    [string]$TitleContains = '',
    [string]$ProcessMatch = '^1cv8',
    [int]$WaitMs = 1200,
    [switch]$NoClick
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Windows.Forms

if (-not ('OneCAgentWin32' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

public static class OneCAgentWin32
{
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT
    {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [DllImport("user32.dll")]
    public static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    public static extern bool IsIconic(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);

    [DllImport("user32.dll")]
    public static extern bool SetCursorPos(int x, int y);

    [DllImport("user32.dll")]
    public static extern void mouse_event(
        uint flags, uint dx, uint dy, uint data, UIntPtr extra);

    public const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    public const uint MOUSEEVENTF_LEFTUP = 0x0004;
}
'@
}

function Get-OneCWindows {
    # 1C processes: 1cv8, 1cv8c (thin client), 1cv8s (server).
    Get-Process |
        Where-Object {
            $_.MainWindowHandle -ne 0 -and
            $_.ProcessName -match $ProcessMatch
        } |
        ForEach-Object {
            [pscustomobject]@{
                Pid = $_.Id
                Handle = $_.MainWindowHandle
                Title = $_.MainWindowTitle
            }
        }
}

$windows = @(Get-OneCWindows)

if ($Mode -eq 'list') {
    if ($windows.Count -eq 0) {
        Write-Output 'ERR:no 1C window found'
        exit 0
    }

    foreach ($window in $windows) {
        Write-Output ('WIN:' + $window.Pid + '|' + $window.Title)
    }

    exit 0
}

if ($windows.Count -eq 0) {
    Write-Output 'ERR:no 1C window found'
    exit 0
}

function Format-Windows($items) {
    ($items | ForEach-Object { $_.Title }) -join ' | '
}

$target = $null

if ($TitleContains) {
    $target = $windows |
        Where-Object { $_.Title -like ('*' + $TitleContains + '*') } |
        Select-Object -First 1

    if (-not $target) {
        Write-Output ('ERR:no 1C window with "' + $TitleContains +
            '" in title; open windows: ' + (Format-Windows $windows))
        exit 0
    }
}
elseif ($windows.Count -gt 1) {
    # Guessing here would silently read the wrong report, which is worse
    # than asking the operator to name the window.
    Write-Output ('ERR:several 1C windows open, name one of them: ' +
        (Format-Windows $windows))
    exit 0
}
else {
    $target = $windows | Select-Object -First 1
}

try {
    if ([OneCAgentWin32]::IsIconic($target.Handle)) {
        [void][OneCAgentWin32]::ShowWindow($target.Handle, 9)
        Start-Sleep -Milliseconds 300
    }

    [void][OneCAgentWin32]::SetForegroundWindow($target.Handle)
    Start-Sleep -Milliseconds 250

    if (-not $NoClick) {
        $rect = New-Object OneCAgentWin32+RECT
        if ([OneCAgentWin32]::GetWindowRect($target.Handle, [ref]$rect)) {
            $x = [int](($rect.Left + $rect.Right) / 2)
            $y = [int](($rect.Top + $rect.Bottom) / 2)
            [void][OneCAgentWin32]::SetCursorPos($x, $y)
            Start-Sleep -Milliseconds 120
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTDOWN, 0, 0, 0, [UIntPtr]::Zero)
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTUP, 0, 0, 0, [UIntPtr]::Zero)
            Start-Sleep -Milliseconds 250
        }
    }

    # Table documents in 1C copy as tab separated text, exactly what the
    # parser expects.
    #
    # The clipboard is cleared first: without this an old clipboard
    # content would be returned as report data whenever Ctrl+C does not
    # reach the table, and the caller could not tell the two apart.
    Set-Clipboard -Value ''

    [System.Windows.Forms.SendKeys]::SendWait('^a')
    Start-Sleep -Milliseconds 250
    [System.Windows.Forms.SendKeys]::SendWait('^c')
    Start-Sleep -Milliseconds $WaitMs

    $text = Get-Clipboard -Raw

    if ([string]::IsNullOrWhiteSpace($text)) {
        Write-Output 'ERR:clipboard is empty after Ctrl+A, Ctrl+C'
        exit 0
    }

    $base64 = [Convert]::ToBase64String(
        [System.Text.Encoding]::UTF8.GetBytes($text))

    Write-Output ('OK:' + $base64)
}
catch {
    $message = $_.Exception.Message -replace '[\r\n]+', ' '
    Write-Output ('ERR:' + $message)
}

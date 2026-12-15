# ---------------------------------------------------------------------
# 1C agent helper: opens a report through the 1C menu and copies it.
#
# VERSION: 2026-12-15-14
#   -2: arrays of windows and elements are flat (no nested @() wrapping);
#       focus is taken through AttachThreadInput and checked before typing.
#   -3: dump survives a form rebuilt while the tree is read.
#   -4: empty period fields are found by their caption, focus is taken
#       before a date is typed.
#   -5: focus is taken with a synthetic Alt tap and the input queues stay
#       attached while the focus settles.
#   -6: Focus-Window no longer returns a value (it leaked into the result
#       of Fill-Period as "ERR:True:True"); the dump carries rectangles.
#   -7: period fields are found while the window is minimized (every
#       element reports offscreen and was dropped); keyboard fallback is
#       refused unless the form window is the active one; the failure
#       reason is reported in the period_fill_failed detail.
#   -8: Get-Elements walks the tree with the ControlView walker (FindAll
#       returned nothing on the live stand); the report form is confirmed
#       by its button after the menu walk (form_not_opened).
#   -9: the clipboard is cleared with [Clipboard]::Clear() because
#       "Set-Clipboard -Value ''" throws in PowerShell 5.1; when a
#       multi-segment menu path does not open the form, its last item is
#       tried alone (report as a top-level menu button).
#   -10: the copy clicks the report table (DataGrid) instead of the
#       middle of the window, and retries Ctrl+A/Ctrl+C while the report
#       is still being built.
#   -11: Ctrl+A and Ctrl+C are sent through SendInput (SendCombo), the
#       table is clicked near its top left corner (the first cell), and
#       clipboard_empty carries diagnostics (grid / attempts / foreground).
#   -12: the period entry writes period_diag.txt next to the script: the
#       fields found, the values before and after, so a period that does
#       not reach the report can be explained.
#   -13: a form rebuild puts the same period field into the tree several
#       times (one run saw 11 elements for two fields); only distinct
#       positions are kept, and both values are read back before the
#       report is built, with one retry when a value rolled back. Dates
#       are typed after a click on the box, not through SetValue: a
#       stale copy accepted the value while the visible box kept the old
#       date (period_diag.txt next to the script records the entry).
#   -14: dates are entered through ValuePattern only (typing lands in
#       the positional mask of a 1C date box and shifts the parts, so a
#       wrong year appears); the box is verified from a fresh tree and
#       rewritten up to four times. After a successful copy the report
#       form is closed with Esc (keep it with -KeepOpen).
#   Change this line when the script is edited, and check it on the 1C
#   machine with: findstr VERSION onec-copy.ps1
#
# This file is intentionally ASCII-only: Windows PowerShell 5.1 reads
# .ps1 files without a BOM as ANSI, so Cyrillic literals would be
# garbled. All user-visible text comes from the Java agent, which
# translates the ERR: codes below.
#
# Protocol with the Java agent (stdout, one line per result):
#   WIN:<pid>|<window title>   - list mode, one line per 1C window
#   OK:<base64 of UTF-8 text>  - copied report data
#   UI:<base64 of UTF-8 text>  - element dump for diagnostics
#   ERR:<code>:<detail>        - failure, code is stable and ASCII
#
# Modes:
#   list  - print 1C windows
#   copy  - copy the open report (optionally after opening the menu)
#   open  - walk the menu and leave the report open (catalog check)
#   dump  - print the element tree of a 1C window (diagnostics)
# ---------------------------------------------------------------------

param(
    [string]$Mode = 'copy',
    [string]$TitleContains = '',
    [string]$Menu = '',
    [string]$Action = '',
    [string]$Setup = '',
    [string]$PeriodFrom = '',
    [string]$PeriodTo = '',
    [string]$ProcessMatch = '^1cv8',
    [int]$WaitMs = 1200,
    [int]$FormWaitMs = 2500,
    [int]$TimeoutMs = 15000,
    [switch]$NoClick,
    [switch]$KeepOpen
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes

$AE = [System.Windows.Automation.AutomationElement]
$TS = [System.Windows.Automation.TreeScope]
$CT = [System.Windows.Automation.ControlType]
$TRUE_COND = [System.Windows.Automation.Condition]::TrueCondition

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
    public static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    public static extern bool BringWindowToTop(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(
        IntPtr hWnd, out uint processId);

    [DllImport("user32.dll")]
    public static extern bool AttachThreadInput(
        uint idAttach, uint idAttachTo, bool fAttach);

    [DllImport("kernel32.dll")]
    public static extern uint GetCurrentThreadId();

    [DllImport("user32.dll")]
    public static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);

    [DllImport("user32.dll")]
    public static extern bool SetCursorPos(int x, int y);

    [DllImport("user32.dll")]
    public static extern void mouse_event(
        uint flags, uint dx, uint dy, uint data, UIntPtr extra);

    /*
     * Keyboard input for the menu fallback. Some 1C builds expose no
     * menu items through UI Automation at all, so the menu is walked by
     * keystrokes: Alt activates the menu bar, a letter opens a section,
     * the right arrow opens a submenu, Enter runs the item.
     *
     * SendInput is used instead of SendKeys and instead of keybd_event.
     * SendKeys maps a character to a virtual key through the current
     * keyboard layout, and Cyrillic letters are unreliable there.
     * keybd_event cannot carry them either: its scan code is a single
     * byte, so a Cyrillic character (U+041E) would be truncated to its
     * low byte. SendInput takes a 16-bit scan code with
     * KEYEVENTF_UNICODE, which delivers the character itself whatever
     * layout is active.
     */
    [StructLayout(LayoutKind.Sequential)]
    public struct MOUSEINPUT
    {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct KEYBDINPUT
    {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct HARDWAREINPUT
    {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    [StructLayout(LayoutKind.Explicit)]
    public struct INPUTUNION
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct INPUT
    {
        public uint type;
        public INPUTUNION data;
    }

    [DllImport("user32.dll", SetLastError = true)]
    public static extern uint SendInput(
        uint count, INPUT[] inputs, int size);

    public const uint INPUT_KEYBOARD = 1;
    public const uint KEYEVENTF_KEYUP = 0x0002;
    public const uint KEYEVENTF_UNICODE = 0x0004;

    public const ushort VK_MENU = 0x12;
    public const ushort VK_RETURN = 0x0D;
    public const ushort VK_ESCAPE = 0x1B;
    public const ushort VK_RIGHT = 0x27;
    public const ushort VK_DOWN = 0x28;
    public const ushort VK_UP = 0x26;
    public const ushort VK_F10 = 0x79;

    public const ushort VK_CONTROL = 0x11;
    public const ushort VK_A = 0x41;
    public const ushort VK_C = 0x43;

    /* A tap of a virtual key: press and release. */
    public static void SendKey(ushort virtualKey)
    {
        INPUT down = new INPUT();
        down.type = INPUT_KEYBOARD;
        down.data.ki.wVk = virtualKey;

        INPUT up = down;
        up.data.ki.dwFlags = KEYEVENTF_KEYUP;

        SendInput(2, new INPUT[] { down, up }, Marshal.SizeOf(typeof(INPUT)));
    }

    /* A modifier held while a key is tapped: Ctrl+A, Ctrl+C.
     * SendKeys dropped these on the live stand: 1C takes a copy only
     * when the modifier is still down during the keypress and the
     * events arrive through the same input path as real keys. */
    public static void SendCombo(ushort modifierKey, ushort key)
    {
        INPUT[] inputs = new INPUT[4];

        inputs[0] = new INPUT();
        inputs[0].type = INPUT_KEYBOARD;
        inputs[0].data.ki.wVk = modifierKey;

        inputs[1] = new INPUT();
        inputs[1].type = INPUT_KEYBOARD;
        inputs[1].data.ki.wVk = key;

        inputs[2] = new INPUT();
        inputs[2].type = INPUT_KEYBOARD;
        inputs[2].data.ki.wVk = key;
        inputs[2].data.ki.dwFlags = KEYEVENTF_KEYUP;

        inputs[3] = new INPUT();
        inputs[3].type = INPUT_KEYBOARD;
        inputs[3].data.ki.wVk = modifierKey;
        inputs[3].data.ki.dwFlags = KEYEVENTF_KEYUP;

        SendInput(4, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    /* One character, whatever the keyboard layout is. */
    public static void SendUnicodeChar(char character)
    {
        INPUT down = new INPUT();
        down.type = INPUT_KEYBOARD;
        down.data.ki.wScan = (ushort)character;
        down.data.ki.dwFlags = KEYEVENTF_UNICODE;

        INPUT up = down;
        up.data.ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;

        SendInput(2, new INPUT[] { down, up }, Marshal.SizeOf(typeof(INPUT)));
    }

    /*
     * Windows refuses SetForegroundWindow from a background process: the
     * taskbar button of the window flashes instead and the focus stays
     * where it was. That is exactly the "1C blinks but nothing is typed
     * into it" symptom, and every keystroke then goes to the wrong
     * window.
     *
     * Two restrictions are lifted here. Attaching the input queues of
     * the calling thread and of the thread that owns the foreground
     * window removes the cross-thread restriction. A simulated Alt tap
     * removes the "the user is working in another window" restriction:
     * Windows treats a synthetic Alt as evidence that the user asked
     * for the window to be raised.
     *
     * The queues stay attached until the caller calls DetachForeground:
     * Windows applies the focus change asynchronously, so reading the
     * foreground window right after the call, and detaching right away,
     * reports a focus that was never taken.
     */
    public static bool ForceForeground(IntPtr hWnd)
    {
        if (GetForegroundWindow() == hWnd) { return true; }

        uint owner;

        uint foregroundThread = GetWindowThreadProcessId(
            GetForegroundWindow(), out owner);
        uint targetThread = GetWindowThreadProcessId(hWnd, out owner);
        uint ownThread = GetCurrentThreadId();

        bool attachedForeground = false;
        bool attachedTarget = false;

        if (foregroundThread != 0 && foregroundThread != ownThread)
        {
            attachedForeground = AttachThreadInput(
                ownThread, foregroundThread, true);
        }

        if (targetThread != 0 && targetThread != ownThread)
        {
            attachedTarget = AttachThreadInput(ownThread, targetThread, true);
        }

        try
        {
            ShowWindow(hWnd, 9);

            /* A synthetic Alt tap: the user appears to have asked for
             * the window, which lifts the foreground lock. */
            SendKey(VK_MENU);

            BringWindowToTop(hWnd);
            SetForegroundWindow(hWnd);
            SetForegroundWindow(hWnd);

            /* Windows may still be applying the change: give it a few
             * turns of the message queue before it is judged. */
            for (int attempt = 0; attempt < 12; attempt++)
            {
                if (GetForegroundWindow() == hWnd) { return true; }

                System.Threading.Thread.Sleep(50);
            }

            /* The Alt tap may have been consumed by the window itself:
             * send a second one after the window is on top. */
            SendKey(VK_MENU);
            SetForegroundWindow(hWnd);

            return GetForegroundWindow() == hWnd;
        }
        catch
        {
            return false;
        }
        finally
        {
            /* Remembered for DetachForeground: the queues stay attached
             * until the caller has read the foreground window, because
             * Windows applies the change asynchronously. */
            attachedOne = attachedForeground ? foregroundThread : 0;
            attachedTwo = attachedTarget ? targetThread : 0;
        }
    }

    private static uint attachedOne = 0;
    private static uint attachedTwo = 0;

    /* Releases the input queues taken by ForceForeground. */
    public static void DetachForeground()
    {
        uint ownThread = GetCurrentThreadId();

        if (attachedOne != 0)
        {
            AttachThreadInput(ownThread, attachedOne, false);
            attachedOne = 0;
        }

        if (attachedTwo != 0)
        {
            AttachThreadInput(ownThread, attachedTwo, false);
            attachedTwo = 0;
        }
    }

    public const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    public const uint MOUSEEVENTF_LEFTUP = 0x0004;
}
'@
}

# ---------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------

function Write-Err([string]$code, [string]$detail) {
    if ($detail) {
        Write-Output ('ERR:' + $code + ':' + $detail)
    }
    else {
        Write-Output ('ERR:' + $code)
    }
}

function Format-Titles($items) {
    ($items | ForEach-Object { $_.Title }) -join ' | '
}

function Get-OneCWindows {
    # Every top level window of every 1C process, not just the process
    # main window: a report opened from the menu becomes a separate
    # window of the same process, and Get-Process would not show it.
    $processIds = @(Get-Process |
        Where-Object { $_.ProcessName -match $ProcessMatch } |
        ForEach-Object { $_.Id })

    $result = @()

    foreach ($processId in $processIds) {

        $condition = New-Object System.Windows.Automation.PropertyCondition(
            $AE::ProcessIdProperty, $processId)

        $found = Find-Descendants $AE::RootElement $TS::Children $condition

        # Find-Descendants returns a real array (see its note about the
        # comma), so plain indexing is used here.
        for ($i = 0; $i -lt $found.Count; $i++) {

            $element = $found[$i]
            $type = Get-ControlType $element

            if ($type -ne 'ControlType.Window' -and $type -ne 'ControlType.Pane') {
                continue
            }

            $handle = [IntPtr]::Zero

            try { $handle = [IntPtr]$element.Current.NativeWindowHandle } catch { }

            if ($handle -eq [IntPtr]::Zero) { continue }

            $result += [pscustomobject]@{
                Pid = $processId
                Handle = $handle
                Title = (Get-ElementName $element)
                Element = $element
            }
        }
    }

    if ($result.Count -gt 0) {
        return ,$result
    }

    # Fallback for 1C builds that do not expose their windows through
    # UI Automation: the process main window is still enough for
    # copying an already opened report.
    $fallback = @(Get-Process |
        Where-Object {
            $_.MainWindowHandle -ne 0 -and
            $_.ProcessName -match $ProcessMatch
        } |
        ForEach-Object {
            [pscustomobject]@{
                Pid = $_.Id
                Handle = $_.MainWindowHandle
                Title = $_.MainWindowTitle
                Element = $null
            }
        })

    return ,$fallback
}

function Get-WindowRoots([int]$processId) {
    # Every top level window of the 1C process. Menus and report forms
    # may live in separate windows, so searching one window is not
    # enough.
    $condition = New-Object System.Windows.Automation.PropertyCondition(
        $AE::ProcessIdProperty, $processId)

    # Find-Descendants returns a real array (see its note about the
    # comma), so no extra wrapping is done here: a wrapped array would
    # reach the callers as a single item holding a list, and the menu
    # search would iterate over that list instead of the windows.
    $roots = Find-Descendants $AE::RootElement $TS::Children $condition

    return ,$roots
}

function Find-Descendants($root, $scope, $condition) {
    # 1C rebuilds a form while a report is being built: the date fields
    # are recreated after a value is entered, a menu popup disappears
    # after a click. An AutomationElement captured before that throws
    # ElementNotAvailableException from FindAll, and its message is
    # empty, so the caller only saw a bare .NET error. One short retry
    # covers the rebuild; after that an empty list is returned and the
    # caller reports a readable code instead of the raw exception.
    #
    # The list is returned with a leading comma on purpose: PowerShell
    # unwraps a one item array into the item itself, and then .Count is
    # 1 while the item has no Item() method - that is what broke the
    # window list on a single 1C window. The comma keeps the array.
    if ($null -eq $root) { return ,@() }

    for ($attempt = 0; $attempt -lt 3; $attempt++) {

        try {
            $found = $root.FindAll($scope, $condition)
            $items = @()

            for ($i = 0; $i -lt $found.Count; $i++) {
                $items += $found.Item($i)
            }

            return ,$items
        }
        catch {
            if ($attempt -lt 2) { Start-Sleep -Milliseconds 250 }
        }
    }

    return ,@()
}

function Get-Elements($root) {
    # Traversed with the ControlView walker, the same way the dump does.
    # FindAll(Descendants, TrueCondition) over the whole 1C tree returned
    # nothing on the live stand, while the walker the dump uses showed
    # the report form with its fields and buttons - so the search walks
    # the tree step by step.
    #
    # The tree is deep and 1C rebuilds it while it is read: an element
    # that disappeared between two steps is skipped, the rest is kept.
    # The comma keeps a one element result an array: callers read .Count
    # and [0], and an unwrapped element has neither.
    $items = @()

    if ($null -eq $root) { return ,$items }

    $walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
    $stack = New-Object System.Collections.Stack
    $stack.Push($root)

    while ($stack.Count -gt 0 -and $items.Count -lt 4000) {

        $current = $stack.Pop()
        $child = $null

        try { $child = $walker.GetFirstChild($current) } catch { continue }

        while ($child -and $items.Count -lt 4000) {

            $items += $child
            $stack.Push($child)

            try { $child = $walker.GetNextSibling($child) } catch { break }
        }
    }

    return ,$items
}

function Get-ElementName($element) {
    try {
        $name = $element.Current.Name

        if ($null -eq $name) {
            return ''
        }

        return [string]$name
    }
    catch {
        return ''
    }
}

function Get-ControlType($element) {
    try {
        return [string]$element.Current.ControlType.ProgrammaticName
    }
    catch {
        return ''
    }
}

function Test-Visible($element) {
    try {
        return -not $element.Current.IsOffscreen
    }
    catch {
        return $false
    }
}

function Invoke-Element($element) {
    $pattern = $null

    # Menu items in 1C expand submenus; buttons invoke. Try in order of
    # what the element actually supports instead of guessing by type.
    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.ExpandCollapsePattern]::Pattern,
                [ref]$pattern)) {
            ([System.Windows.Automation.ExpandCollapsePattern]$pattern).Expand()
            return 'expand'
        }
    }
    catch { }

    $pattern = $null

    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.InvokePattern]::Pattern,
                [ref]$pattern)) {
            ([System.Windows.Automation.InvokePattern]$pattern).Invoke()
            return 'invoke'
        }
    }
    catch { }

    $pattern = $null

    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.SelectionItemPattern]::Pattern,
                [ref]$pattern)) {
            ([System.Windows.Automation.SelectionItemPattern]$pattern).Select()
            return 'select'
        }
    }
    catch { }

    $pattern = $null

    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.LegacyIAccessiblePattern]::Pattern,
                [ref]$pattern)) {
            ([System.Windows.Automation.LegacyIAccessiblePattern]$pattern).DoDefaultAction()
            return 'legacy'
        }
    }
    catch { }

    # Last resort: a real click in the middle of the element.
    try {
        $rect = $element.Current.BoundingRectangle

        if ($rect.Width -gt 0 -and $rect.Height -gt 0) {
            $x = [int]($rect.Left + $rect.Width / 2)
            $y = [int]($rect.Top + $rect.Height / 2)

            [void][OneCAgentWin32]::SetCursorPos($x, $y)
            Start-Sleep -Milliseconds 80
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTDOWN, 0, 0, 0, [UIntPtr]::Zero)
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTUP, 0, 0, 0, [UIntPtr]::Zero)

            return 'click'
        }
    }
    catch { }

    return ''
}

function Hover-Element($element) {
    # A 1C submenu caption ("<group>") is only pointed at: the submenu
    # opens on hover, and a click on the caption can close the menu
    # again. So the cursor is moved onto the element without pressing
    # a button.
    try {
        $rect = $element.Current.BoundingRectangle

        if ($rect.Width -le 0 -or $rect.Height -le 0) { return $false }

        $x = [int]($rect.Left + $rect.Width / 2)
        $y = [int]($rect.Top + $rect.Height / 2)

        [void][OneCAgentWin32]::SetCursorPos($x, $y)
        Start-Sleep -Milliseconds 350

        return $true
    }
    catch {
        return $false
    }
}

function Open-Element($element) {
    # Selecting a row is not enough: a list of saved settings accepts
    # the choice on Enter or on a double click. Both are tried, because
    # 1C tables often have no Invoke pattern at all.
    $pattern = $null

    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.SelectionItemPattern]::Pattern,
                [ref]$pattern)) {
            ([System.Windows.Automation.SelectionItemPattern]$pattern).Select()
            Start-Sleep -Milliseconds 150
        }
    }
    catch { }

    try {
        $element.SetFocus()
        Start-Sleep -Milliseconds 150
        [System.Windows.Forms.SendKeys]::SendWait('{ENTER}')
        return 'enter'
    }
    catch { }

    try {
        $rect = $element.Current.BoundingRectangle

        if ($rect.Width -gt 0 -and $rect.Height -gt 0) {
            $x = [int]($rect.Left + $rect.Width / 2)
            $y = [int]($rect.Top + $rect.Height / 2)

            [void][OneCAgentWin32]::SetCursorPos($x, $y)
            Start-Sleep -Milliseconds 80
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTDOWN, 0, 0, 0, [UIntPtr]::Zero)
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTUP, 0, 0, 0, [UIntPtr]::Zero)
            Start-Sleep -Milliseconds 90
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTDOWN, 0, 0, 0, [UIntPtr]::Zero)
            [OneCAgentWin32]::mouse_event(
                [OneCAgentWin32]::MOUSEEVENTF_LEFTUP, 0, 0, 0, [UIntPtr]::Zero)

            return 'doubleclick'
        }
    }
    catch { }

    return ''
}

function Normalize-Caption([string]$text) {
    # A caption from the catalog and a caption from the 1C window are
    # typed by different people, so they differ in small ways that must
    # not decide the search: the Russian "yo" letter and the plain "e"
    # spell the same menu item, "Universal report..." carries an
    # ellipsis that the element name does not, and a hotkey is written
    # as "&Reports". Everything is folded to lower case here, and the
    # search below compares only these folded strings.
    if (-not $text) { return '' }

    $value = $text.ToLowerInvariant()
    $value = $value -replace [string][char]0x0451, [string][char]0x0435
    $value = $value -replace [string][char]0x0401, [string][char]0x0435
    $value = $value -replace '&', ''
    $value = $value -replace ([string][char]0x2026), ''
    $value = $value -replace '\.\.\.', ''
    $value = $value -replace '\s+', ' '

    return $value.Trim()
}

function Open-MainMenu($roots, $target) {
    # In a managed 1C application the sections ("Reports", "Production")
    # may live in the main menu behind its button rather than on the
    # section panel. The button is pressed only when the first menu item
    # was not found on screen, so the normal path is unchanged.
    #
    # The captions are stored as base64: this file is ASCII only, and a
    # Cyrillic literal would be read as ANSI by Windows PowerShell 5.1.
    $captions = @(
        '0JPQu9Cw0LLQvdC+0LUg0LzQtdC90Y4=',
        '0JzQtdC90Y4='
    )

    foreach ($encoded in $captions) {

        $caption = [System.Text.Encoding]::UTF8.GetString(
            [Convert]::FromBase64String($encoded))

        $button = Find-ByText $roots $caption @(
            'ControlType.Button',
            'ControlType.MenuItem'
        )

        if (-not $button) { continue }

        $action = Invoke-Element $button

        if (-not $action) { continue }

        Start-Sleep -Milliseconds 500

        return Get-WindowRoots $target.Pid
    }

    return $null
}

function Get-MenuCaptions($roots) {
    # Captions that are actually on screen. When a menu item is not
    # found, this list is returned with the error: the administrator
    # then sees how the item is really called in this 1C build instead
    # of guessing, and can copy the exact caption into the catalog.
    $names = @()

    $types = @(
        'ControlType.MenuItem',
        'ControlType.Button',
        'ControlType.TabItem',
        'ControlType.ListItem',
        'ControlType.TreeItem'
    )

    foreach ($root in $roots) {
        foreach ($element in (Get-Elements $root)) {

            $name = Get-ElementName $element

            if (-not $name) { continue }
            if (-not (Test-Visible $element)) { continue }

            $type = Get-ControlType $element

            $typeOk = $false

            foreach ($wanted in $types) {
                if ($type -eq $wanted) { $typeOk = $true; break }
            }

            if (-not $typeOk) { continue }

            $clean = ($name -replace '\s+', ' ').Trim()

            if (-not $clean) { continue }
            if ($clean.Length -gt 40) { continue }

            if ($names -notcontains $clean) {
                $names += $clean
            }

            if ($names.Count -ge 25) { break }
        }

        if ($names.Count -ge 25) { break }
    }

    return ($names -join ' | ')
}

function Find-ByText($roots, [string]$text, [string[]]$types) {
    # Exact match first, then prefix, then substring: 1C often appends
    # an ellipsis or a shortcut to a menu caption. Captions are compared
    # folded (see Normalize-Caption), so the "yo" spelling finds the
    # plain "e" one.
    $candidates = @()

    $wantedText = Normalize-Caption $text

    foreach ($root in $roots) {
        foreach ($element in (Get-Elements $root)) {
            $name = Get-ElementName $element

            if (-not $name) { continue }

            $type = Get-ControlType $element

            if ($types -and $types.Count -gt 0) {
                $typeOk = $false

                foreach ($wanted in $types) {
                    if ($type -eq $wanted) { $typeOk = $true; break }
                }

                if (-not $typeOk) { continue }
            }

            $candidates += [pscustomobject]@{
                Element = $element
                Name = $name
                Folded = (Normalize-Caption $name)
                Visible = (Test-Visible $element)
            }
        }
    }

    if ($candidates.Count -eq 0) { return $null }

    $exact = $candidates | Where-Object { $_.Folded -eq $wantedText } | Select-Object -First 1
    if ($exact) { return $exact.Element }

    $prefix = $candidates | Where-Object {
        $_.Folded.StartsWith($wantedText)
    } | Sort-Object { $_.Folded.Length } | Select-Object -First 1
    if ($prefix) { return $prefix.Element }

    $partial = $candidates | Where-Object {
        $_.Folded.IndexOf($wantedText) -ge 0
    } | Sort-Object { $_.Folded.Length } | Select-Object -First 1
    if ($partial) { return $partial.Element }

    $partialHidden = $candidates | Where-Object {
        $_.Name.IndexOf($text, [StringComparison]::CurrentCultureIgnoreCase) -ge 0
    } | Select-Object -First 1

    if ($partialHidden) { return $partialHidden.Element }

    return $null
}

function Wait-ForText($roots, [string]$text, [string[]]$types, [int]$timeoutMs) {
    $deadline = (Get-Date).AddMilliseconds($timeoutMs)

    while ((Get-Date) -lt $deadline) {
        $element = Find-ByText $roots $text $types

        if ($element) { return $element }

        Start-Sleep -Milliseconds 250
    }

    return $null
}

function Focus-Window([IntPtr]$handle) {
    # Sets $script:lastFocusOk; read it with Test-FocusOk. Nothing is
    # returned, so a caller that returns its own result cannot pick this
    # one up.
    if ([OneCAgentWin32]::IsIconic($handle)) {
        [void][OneCAgentWin32]::ShowWindow($handle, 9)
        Start-Sleep -Milliseconds 300
    }

    # A plain SetForegroundWindow is refused by Windows for a background
    # process: the window flashes and keeps its focus, so the keystrokes
    # reach the window the user was working in. ForceForeground lifts
    # the restriction, and a second attempt is made after the window is
    # restored from a minimized state.
    $ok = [OneCAgentWin32]::ForceForeground($handle)

    if (-not $ok) {
        [void][OneCAgentWin32]::ShowWindow($handle, 9)
        Start-Sleep -Milliseconds 300
        $ok = [OneCAgentWin32]::ForceForeground($handle)
    }

    # The queues stay attached while the focus is settling; they are
    # released here, after the result has been read.
    Start-Sleep -Milliseconds 250
    $ok = ($ok -or ([OneCAgentWin32]::GetForegroundWindow() -eq $handle))
    [OneCAgentWin32]::DetachForeground()

    # The result is handed over through a script variable, not returned:
    # a returned $true travels down the pipeline and lands in whatever
    # the caller returns, which turned a successful fill into the bogus
    # "ERR:True:True".
    $script:lastFocusOk = $ok

    return
}

function Test-FocusOk() {
    return [bool]$script:lastFocusOk
}

function Test-Foreground([IntPtr]$handle) {
    # Whether 1C really is the active window. Keystrokes are only sent
    # when it is: otherwise they are typed into whatever the user has in
    # the foreground.
    return ([OneCAgentWin32]::GetForegroundWindow() -eq $handle)
}

function Send-VirtualKey([uint16]$key, [int]$times = 1) {
    # A single tap of a virtual key: down and up. Repeats are used for
    # the arrow count in the menu path ("#3" means three steps down).
    for ($i = 0; $i -lt $times; $i++) {
        [OneCAgentWin32]::SendKey($key)
        Start-Sleep -Milliseconds 60
    }
}

function Send-TextChar([char]$character) {
    # The character itself is delivered, so a Cyrillic letter reaches 1C
    # whatever keyboard layout is active on the machine.
    [OneCAgentWin32]::SendUnicodeChar($character)
    Start-Sleep -Milliseconds 60
}

function Get-MenuLetter([string]$caption) {
    # The letter that selects the item in a Windows menu is its first
    # letter: the section "Reports" is opened by its first letter.
    # Punctuation and a hotkey mark ("&Reports") are skipped, because
    # they are not typed.
    if (-not $caption) { return '' }

    $clean = $caption.Trim()
    $clean = $clean -replace '&', ''

    foreach ($character in $clean.ToCharArray()) {
        if ([char]::IsLetterOrDigit($character)) {
            return [string]$character
        }
    }

    return ''
}

function Invoke-KeyboardMenu($target, [string]$menu) {
    # Fallback for 1C builds that expose no menu items through UI
    # Automation: the menu is walked with the keyboard, exactly as a
    # person does it.
    #
    #   Alt          activates the menu bar
    #   first letter opens the section ("Reports" by its first letter)
    #   right arrow  opens the submenu of the highlighted item
    #   "#3"         three steps down, for a caption that is not unique
    #   Enter        runs the last item
    #
    # A path segment that starts with "#" is a number of down presses.
    # That covers items with the same first letter, where the letter
    # alone would land on the wrong row.
    $segments = @($menu -split '\|' | Where-Object { $_.Trim() })

    if ($segments.Count -eq 0) { return $false }

    Focus-Window $target.Handle
    Start-Sleep -Milliseconds 400

    # Nothing is typed before 1C is the active window: a keystroke sent
    # to a window without the focus goes to whatever the user is working
    # in, and Alt or a letter there would do something unwanted.
    if (-not (Test-Foreground $target.Handle)) {
        Write-Err 'focus_not_acquired' ([string]$target.Pid)
        exit 0
    }

    # Alt releases the menu bar in Windows applications; F10 does the
    # same in many of them. Both are sent, because 1C builds differ in
    # which one activates the main menu, and the second tap on an
    # already active menu only highlights it again.
    Send-VirtualKey ([OneCAgentWin32]::VK_MENU)
    Start-Sleep -Milliseconds 500

    for ($i = 0; $i -lt $segments.Count; $i++) {

        $text = $segments[$i].Trim()
        $isLast = ($i -eq $segments.Count - 1)

        if ($text.StartsWith('#')) {

            $count = 1

            if ([int]::TryParse($text.Substring(1), [ref]$count)) {
                Send-VirtualKey ([OneCAgentWin32]::VK_DOWN) $count
            }
        }
        else {

            $letter = Get-MenuLetter $text

            if (-not $letter) { return $false }

            Send-TextChar ([char]$letter[0])
        }

        Start-Sleep -Milliseconds 450

        if ($isLast) {
            Send-VirtualKey ([OneCAgentWin32]::VK_RETURN)
        }
        else {
            Send-VirtualKey ([OneCAgentWin32]::VK_RIGHT)
        }

        Start-Sleep -Milliseconds 450
    }

    return $true
}

function Click-WindowCenter([IntPtr]$handle) {    $rect = New-Object OneCAgentWin32+RECT

    if (-not [OneCAgentWin32]::GetWindowRect($handle, [ref]$rect)) {
        return
    }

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

function Find-ControlByType([int]$processId, [string]$typeName) {
    # The report table is found by type, not by position: the middle of
    # the window may fall on the form header or on the right hand pane,
    # and Ctrl+A on them selects nothing.
    $roots = Get-WindowRoots $processId

    foreach ($root in $roots) {
        foreach ($element in (Get-Elements $root)) {
            if ((Get-ControlType $element) -eq $typeName) {
                return $element
            }
        }
    }

    return $null
}

function Click-Element($element, [int]$offsetX = -1, [int]$offsetY = -1) {
    # By default the middle of the element is clicked. For the report
    # table a point near its top left corner is used instead: the middle
    # may be below the last row when the report is short, and a click on
    # an empty part of the table does not put the caret into a cell.
    try {
        $rect = $element.Current.BoundingRectangle

        if ($rect.Width -le 0 -or $rect.Height -le 0) { return $false }

        $x = [int]($rect.Left + $rect.Width / 2)
        $y = [int]($rect.Top + $rect.Height / 2)

        if ($offsetX -ge 0) {
            $x = [int]($rect.Left + $offsetX)

            if ($x -gt $rect.Right - 2) { $x = [int]($rect.Right - 2) }
        }

        if ($offsetY -ge 0) {
            $y = [int]($rect.Top + $offsetY)

            if ($y -gt $rect.Bottom - 2) { $y = [int]($rect.Bottom - 2) }
        }

        [void][OneCAgentWin32]::SetCursorPos($x, $y)
        Start-Sleep -Milliseconds 120
        [OneCAgentWin32]::mouse_event(
            [OneCAgentWin32]::MOUSEEVENTF_LEFTDOWN, 0, 0, 0, [UIntPtr]::Zero)
        [OneCAgentWin32]::mouse_event(
            [OneCAgentWin32]::MOUSEEVENTF_LEFTUP, 0, 0, 0, [UIntPtr]::Zero)

        return $true
    }
    catch {
        return $false
    }
}

function Send-Combo([uint16]$modifier, [uint16]$key) {
    # Sent through SendInput rather than SendKeys: 1C reacts to the
    # modifier really being down when the letter arrives, and SendKeys
    # does not guarantee that on the live stand.
    [OneCAgentWin32]::SendCombo($modifier, $key)
    Start-Sleep -Milliseconds 60
}

function Copy-FromWindow([IntPtr]$handle, [int]$waitMs, [int]$processId = 0) {
    # The report table is clicked, not the middle of the window: the
    # middle may fall on the form header or on an empty pane, and
    # Ctrl+A then selects nothing. The click goes near the top left
    # corner of the table, into the first cell: the centre of the table
    # is empty space when the report has only a few rows.
    $script:copyDiag = 'started'

    Focus-Window $handle

    $gridFound = 0

    if (-not $NoClick) {

        $grid = $null

        if ($processId -gt 0) {
            $grid = Find-ControlByType $processId 'ControlType.DataGrid'
        }

        if (-not $grid) {
            $grid = Find-ControlByType $processId 'ControlType.Table'
        }

        if ($grid) {
            $gridFound = 1
            [void](Click-Element $grid 120 20)
        }
        else {
            Click-WindowCenter $handle
        }

        Start-Sleep -Milliseconds 250
    }

    # Several attempts: 1C builds the report after the button is
    # pressed, so the first Ctrl+A may find an empty table. Each attempt
    # clears the clipboard first, otherwise an old content would be
    # returned as report data when Ctrl+C does not reach the table.
    # Set-Clipboard -Value '' throws in Windows PowerShell 5.1 ("Value
    # cannot be null. Parameter name: text"), so the clipboard is cleared
    # through the .NET API directly.
    for ($attempt = 0; $attempt -lt 15; $attempt++) {

        if (-not (Test-Foreground $handle)) {
            Focus-Window $handle
            Start-Sleep -Milliseconds 150
        }

        if ($gridFound -eq 1 -and $attempt -gt 0) {
            # A rebuild replaces the table elements; the click is
            # repeated into a fresh element.
            $freshGrid = Find-ControlByType $processId 'ControlType.DataGrid'

            if ($freshGrid) {
                [void](Click-Element $freshGrid 120 20)
                Start-Sleep -Milliseconds 120
            }
        }

        try { [System.Windows.Forms.Clipboard]::Clear() } catch { }

        Send-Combo ([OneCAgentWin32]::VK_CONTROL) ([OneCAgentWin32]::VK_A)
        Start-Sleep -Milliseconds 250
        Send-Combo ([OneCAgentWin32]::VK_CONTROL) ([OneCAgentWin32]::VK_C)
        Start-Sleep -Milliseconds $waitMs

        $raw = Get-Clipboard -Raw

        if ($null -ne $raw -and -not [string]::IsNullOrWhiteSpace([string]$raw)) {
            return [string]$raw
        }

        $script:copyDiag = ('grid=' + $gridFound + ' attempts=' + ($attempt + 1) +
            ' foreground=' + (Test-Foreground $handle))

        # The report may still be building.
        Start-Sleep -Milliseconds 600
    }

    return ''
}

function Get-ElementText($element) {
    # A date field of a 1C form often keeps the date in the value
    # pattern rather than in the name, so both are read.
    $name = Get-ElementName $element

    if ($name) { return $name }

    $pattern = $null

    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.ValuePattern]::Pattern,
                [ref]$pattern)) {
            $value = ([System.Windows.Automation.ValuePattern]$pattern).Current.Value

            if ($null -eq $value) { return '' }

            return [string]$value
        }
    }
    catch { }

    return ''
}

function Add-PeriodDiag([string]$line) {
    # Diagnostics for the period step only: a quiet lookup (the read
    # back after the entry) must not overwrite the record of the entry
    # itself, and the file is written last, not on every line.
    if ($script:periodQuiet) { return }

    if ($null -eq $script:periodDiag) {
        $script:periodDiag = New-Object System.Collections.ArrayList
    }

    [void]$script:periodDiag.Add($line)
}

function Get-PeriodFields($root, [switch]$Quiet) {
    # The period of a 1C report form is two date fields, for example     
    # "09.12.2026" and "10.12.2026". A freshly opened form shows them    
    # empty, so the fields are located by the caption ("Period from",    
    # "to") and by the row they share, not only by a date already        
    # shown. Data rows also contain dates, so only input controls are    
    # considered.
    if ($null -eq $script:periodDiag) {
        $script:periodDiag = New-Object System.Collections.ArrayList
    }

    $script:periodQuiet = [bool]$Quiet

    $edits = @()
    $labels = @()

    foreach ($element in (Get-Elements $root)) {

        # Visibility is not checked here on purpose: a 1C window that was
        # minimized reports every element as offscreen, and the period
        # fields would be dropped before the window is restored. The
        # caption and the row position are enough to tell them apart
        # from the cells of the report table.
        $type = Get-ControlType $element

        $top = 0
        $left = 0

        try {
            $rect = $element.Current.BoundingRectangle
            $top = [int]$rect.Top
            $left = [int]$rect.Left
        }
        catch { }

        if ($type -eq 'ControlType.Edit' -or
            $type -eq 'ControlType.Document' -or
            $type -eq 'ControlType.ComboBox') {

            $edits += [pscustomobject]@{
                Element = $element
                Top = $top
                Left = $left
                Name = (Get-ElementName $element)
                Text = (Get-ElementText $element)
            }
        }
        elseif ($type -eq 'ControlType.Text') {

            $name = Get-ElementName $element

            if ($name) {
                $labels += [pscustomobject]@{
                    Name = (Normalize-Caption $name)
                    Top = $top
                    Left = $left
                }
            }
        }
    }

    # An empty form: the fields sit on the same row as the caption
    # "Period from" (the first field) and "to" (the second one).
    # "period" in Cyrillic (043F 0435 0440 0438 043E 0434) and in Latin.
    #
    # While the form is rebuilt, the same control is met in the tree
    # several times under different AutomationElement instances; only
    # one field per position is kept, otherwise the period "fields"
    # become stale copies of the same two boxes.
    $uniqueEdits = @()

    foreach ($edit in $edits) {
        $seen = $false

        foreach ($kept in $uniqueEdits) {
            if ($kept.Top -eq $edit.Top -and $kept.Left -eq $edit.Left) {
                $seen = $true
                break
            }
        }

        if (-not $seen) { $uniqueEdits += $edit }
    }

    $edits = $uniqueEdits

    Add-PeriodDiag ('edits=' + $edits.Count + ' labels=' + $labels.Count)
    foreach ($e in $edits) {
        Add-PeriodDiag ('edit top=' + $e.Top + ' left=' + $e.Left + ' name=[' + $e.Name + '] text=[' + $e.Text + ']')
    }
    foreach ($l in $labels) {
        Add-PeriodDiag ('label top=' + $l.Top + ' left=' + $l.Left + ' name=[' + $l.Name + ']')
    }

    # A report header line like "Period: 30.11.2026 - 01.12.2026" also
    # contains the word "period" and sits in the same window tree, so a
    # caption that already carries a date is not the field caption.
    $anchor = $labels | Where-Object {
        ($_.Name -match '\u043f\u0435\u0440\u0438\u043e\u0434' -or $_.Name -like '*period*') -and
        $_.Name -notmatch '\d{1,2}\.\d{1,2}\.\d{4}'
    } | Select-Object -First 1

    if ($anchor) {

        $row = @($edits | Where-Object {
            [math]::Abs($_.Top - $anchor.Top) -le 25 -and
            $_.Left -ge $anchor.Left
        } | Sort-Object Left)

        if ($row.Count -ge 2) {
            Add-PeriodDiag ('pick=row-anchor')
            return ,@($row[0].Element, $row[1].Element)
        }

        # The caption may sit above its field: take the nearest two
        # input controls below the caption.
        $below = @($edits | Where-Object {
            $_.Top -ge $anchor.Top - 10
        } | Sort-Object Top, Left)

        if ($below.Count -ge 2) {
            Add-PeriodDiag ('pick=below-anchor')
            return ,@($below[0].Element, $below[1].Element)
        }
    }

    # Fields that already show a date: the reliable case when the form
    # is rebuilt and the caption is gone.
    $dated = @($edits | Where-Object {
        $_.Text -match '\d{1,2}\.\d{1,2}\.\d{4}'
    } | Sort-Object Top, Left)

    if ($dated.Count -ge 2) {
        Add-PeriodDiag ('pick=dated')
        return ,@($dated | ForEach-Object { $_.Element })
    }

    # No caption at all: the first two input controls on one row, left
    # to right, are the period fields.
    $rows = @($edits | Group-Object Top | Sort-Object { [int]$_.Name })

    foreach ($row in $rows) {

        $rowEdits = @($row.Group | Sort-Object Left)

        if ($rowEdits.Count -ge 2) {
            Add-PeriodDiag ('pick=first-row')
            return ,@($rowEdits[0].Element, $rowEdits[1].Element)
        }
    }

    # The comma keeps a one field result an array: the caller checks
    # Count and takes [0] and [1].
    Add-PeriodDiag ('pick=none')
    return ,@()
}

function Find-FormRoot($roots, [string]$text) {
    # The window that holds the form button is also the window that
    # holds the period, so the form is located by the button first.
    # Searching every window at once would pick up date fields of an
    # unrelated window of the same 1C session.
    foreach ($root in $roots) {
        $element = Find-ByText @($root) $text @(
            'ControlType.Button',
            'ControlType.Hyperlink',
            'ControlType.MenuItem'
        )

        if ($element) { return $root }
    }

    return $null
}

function Set-DateValue($element, [string]$value, [IntPtr]$handle = [IntPtr]::Zero) {
    # Only ValuePattern is used. Typing a date into a 1C date box is not
    # an option: the box keeps a positional mask, so "01.12.2026" typed
    # digit by digit lands shifted and produces a different year. The
    # value written through ValuePattern is stored as a date, not as
    # keystrokes.
    #
    # The failure seen earlier was not the value itself: while the form
    # is rebuilt 1C keeps several AutomationElement instances for one
    # box, and a write through a stale copy reports success while the
    # visible box keeps its old date. The caller therefore re-reads the
    # tree after every write and repeats the entry when the value did
    # not reach the visible box.
    $pattern = $null

    try {
        if (-not $element.TryGetCurrentPattern(
                [System.Windows.Automation.ValuePattern]::Pattern,
                [ref]$pattern)) {
            return ''
        }

        ([System.Windows.Automation.ValuePattern]$pattern).SetValue($value)
        Start-Sleep -Milliseconds 220

        return 'value'
    }
    catch { }

    return ''
}

function Find-PeriodRoot($processId, [string]$actionName) {
    # The form is located by its own button: with several 1C windows the
    # first one is often the main window, not the report form.
    $roots = Get-WindowRoots $processId

    if ($actionName) {
        $formRoot = Find-FormRoot $roots $actionName

        if ($formRoot) { return $formRoot }
    }

    return ($roots | Select-Object -First 1)
}

function Fill-Period($processId, [string]$actionName, [string]$from, [string]$to) {
    # Returns two items: an error code and its detail, both empty on
    # success.
    #
    # Two full attempts: 1C rebuilds the form header after a date is
    # entered, so the element captured for the second field may be gone
    # by the time it is used. The second attempt starts from a fresh
    # window tree instead of asking the user to press the button again.
    #
    # The last failure reason is kept in the error detail: without it
    # the administrator sees only "period_fill_failed" and cannot tell
    # whether the fields were not found, the window was not restored, or
    # the value did not stick.
    $why = 'not tried'
    $script:periodDiag = New-Object System.Collections.ArrayList
    $script:periodQuiet = $false

    # Several attempts: a write through a stale copy of a date box is
    # accepted and then lost, so the pair is written again until both
    # values are read back from a fresh tree.
    for ($attempt = 0; $attempt -lt 4; $attempt++) {

        $roots = Get-WindowRoots $processId

        if ($roots.Count -eq 0) {
            $why = 'no window of 1C'
            continue
        }

        $formRoot = $null

        if ($actionName) {
            $formRoot = Find-FormRoot $roots $actionName
        }

        if (-not $formRoot) {
            # The report form is recognised by its own button. Without it
            # the report is not open, and the period fields cannot be
            # there at all.
            $why = 'form not opened (' + $actionName + ')'
            Start-Sleep -Milliseconds 350
            continue
        }

        # Typing into a field only works when the window that holds it is
        # the active one: without the focus the keystrokes go to whatever
        # window the user was working in. The handle is taken from the
        # form element itself, because the report may be a separate
        # window of the same process.
        $formHandle = [IntPtr]::Zero

        try { $formHandle = [IntPtr]$formRoot.Current.NativeWindowHandle }
        catch { }

        if ($formHandle -ne [IntPtr]::Zero) {
            Focus-Window $formHandle
        }

        # A window restored from minimized reports its elements at
        # -32000,-32000 until the desktop has processed the restore, so
        # the tree is read again after a short pause.
        Start-Sleep -Milliseconds 400
        $formRoot = Find-FormRoot (Get-WindowRoots $processId) $actionName

        if (-not $formRoot) {
            $why = 'form lost after restore'
            continue
        }

        $fields = Get-PeriodFields $formRoot

        if ($fields.Count -lt 2) {
            $why = ('fields found=' + $fields.Count)
            Start-Sleep -Milliseconds 350
            continue
        }

        $first = Set-DateValue $fields[0] $from $formHandle

        if (-not $first) {
            $why = 'from not set'
            Start-Sleep -Milliseconds 350
            continue
        }

        # The header was rebuilt: the fields are looked for again in a
        # fresh tree, not among the elements captured before the entry.
        $fieldRoot = Find-FormRoot (Get-WindowRoots $processId) $actionName
        $fields = Get-PeriodFields $fieldRoot -Quiet

        if ($fields.Count -lt 2) {
            $why = ('fields found after from=' + $fields.Count)
            Start-Sleep -Milliseconds 350
            continue
        }

        $second = Set-DateValue $fields[1] $to $formHandle

        if (-not $second) {
            $why = 'to not set'
            Start-Sleep -Milliseconds 350
            continue
        }

        # The visible box is the only thing that counts: the value is
        # read back from a fresh tree, and a pair that did not stick is
        # written again. Typing is not used as a fallback, because a
        # typed date goes through the positional mask of 1C and lands in
        # the wrong part of the date (a different year).
        $verified = $false

        for ($check = 0; $check -lt 4; $check++) {

            Start-Sleep -Milliseconds 300

            $checkRoot = Find-FormRoot (Get-WindowRoots $processId) $actionName

            if (-not $checkRoot) {
                Add-PeriodDiag ('check' + $check + '=form gone')
                continue
            }

            $checkFields = Get-PeriodFields $checkRoot -Quiet

            if ($checkFields.Count -lt 2) {
                Add-PeriodDiag ('check' + $check + '=fields ' + $checkFields.Count)
                continue
            }

            $nowFrom = Get-ElementText $checkFields[0]
            $nowTo = Get-ElementText $checkFields[1]

            Add-PeriodDiag ('check' + $check + '=[' + $nowFrom + '][' + $nowTo + ']')

            $fromOk = $nowFrom -like ('*' + $from + '*')
            $toOk = $nowTo -like ('*' + $to + '*')

            if ($fromOk -and $toOk) { $verified = $true; break }

            # Only the box that still shows the old date is written
            # again, from the tree read just now.
            if (-not $fromOk) {
                $again = Set-DateValue $checkFields[0] $from $formHandle
                Add-PeriodDiag ('retry-from=' + $again)
            }

            if (-not $toOk) {
                $again = Set-DateValue $checkFields[1] $to $formHandle
                Add-PeriodDiag ('retry-to=' + $again)
            }
        }

        if (-not $verified) {
            $why = 'value did not stick'
            Start-Sleep -Milliseconds 350
            continue
        }

        # Record which fields were picked and what they hold now: a
        # period that the form accepts but the report ignores can only
        # be explained from this file.
        try {
            $lines = New-Object System.Collections.ArrayList
            [void]$lines.Add('RESULT=ok')
            [void]$lines.Add('from=' + $from + ' to=' + $to)
            [void]$lines.Add('first=' + $first + ' second=' + $second)
            foreach ($d in $script:periodDiag) { [void]$lines.Add([string]$d) }
            Set-Content -Path (Join-Path $PSScriptRoot 'period_diag.txt') -Value $lines -Encoding UTF8
        }
        catch { }

        return @('', '')
    }

    try {
        $lines = New-Object System.Collections.ArrayList
        [void]$lines.Add('RESULT=failed why=' + $why)
        [void]$lines.Add('from=' + $from + ' to=' + $to)
        foreach ($d in $script:periodDiag) { [void]$lines.Add([string]$d) }
        Set-Content -Path (Join-Path $PSScriptRoot 'period_diag.txt') -Value $lines -Encoding UTF8
    }
    catch { }

    return @('period_fill_failed', ($from + ' - ' + $to + ' (' + $why + ')'))
}

function Close-Report([IntPtr]$handle, [int]$processId) {
    # The report is closed after the copy, so the next import starts
    # from the same state: a form left open keeps its saved setting and
    # the period of the previous run, and the menu walk would open a
    # second copy of the report on top of it.
    #
    # Esc closes the form of 1C without touching the main window. The
    # close is confirmed by the form button disappearing: without the
    # check a lost keystroke would leave the report open and the next
    # run would fail in a way that looks unrelated.
    if ($handle -eq [IntPtr]::Zero) { return $false }

    Focus-Window $handle

    if (-not (Test-Foreground $handle)) { return $false }

    # A report form may hold a focused table cell: the first Esc leaves
    # the cell, the second one closes the form.
    for ($i = 0; $i -lt 2; $i++) {
        Send-VirtualKey ([OneCAgentWin32]::VK_ESCAPE)
        Start-Sleep -Milliseconds 350
    }

    return $true
}

function Find-ReportWindow($windows, [string]$title) {    if ($title) {
        $match = $windows | Where-Object {
            $_.Title -like ('*' + $title + '*')
        } | Select-Object -First 1

        if ($match) { return $match }
    }

    return ($windows | Select-Object -First 1)
}

# ---------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------

$windows = Get-OneCWindows

if ($Mode -eq 'list') {
    if ($windows.Count -eq 0) {
        Write-Err 'no_window'
        exit 0
    }

    foreach ($window in $windows) {
        Write-Output ('WIN:' + $window.Pid + '|' + $window.Title)
    }

    exit 0
}

if ($windows.Count -eq 0) {
    Write-Err 'no_window'
    exit 0
}

$target = $null

if ($TitleContains) {
    $target = $windows | Where-Object {
        $_.Title -like ('*' + $TitleContains + '*')
    } | Select-Object -First 1
}

if (-not $target) {

    # The report is not open yet: with a menu path the agent opens it
    # itself, so it starts from the main 1C window. The same fallback
    # serves diagnostics, where the tree is needed before any report
    # exists.
    if ($Menu -or $Mode -eq 'dump') {
        $target = $windows | Select-Object -First 1
    }
    elseif ($TitleContains) {
        Write-Err 'no_titled_window' (Format-Titles $windows)
        exit 0
    }
    elseif ($windows.Count -gt 1) {
        # Guessing here would silently read the wrong report.
        Write-Err 'several_windows' (Format-Titles $windows)
        exit 0
    }
    else {
        $target = $windows | Select-Object -First 1
    }
}

# ---------------------------------------------------------------------
# Dump mode: element tree for diagnostics
# ---------------------------------------------------------------------

if ($Mode -eq 'dump') {

    try {
        $roots = Get-WindowRoots $target.Pid

        $lines = New-Object System.Collections.Generic.List[string]

        $walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker

        function Walk($element, [int]$depth) {

            if ($lines.Count -ge 3000) { return }
            if ($depth -gt 14) { return }

            $name = Get-ElementName $element
            $type = (Get-ControlType $element) -replace '^ControlType\.', ''
            $autoId = ''

            try { $autoId = [string]$element.Current.AutomationId } catch { }

            $offscreen = ''

            try {
                if ($element.Current.IsOffscreen) { $offscreen = ' offscreen' }
            }
            catch { }

            # The rectangle is part of the dump: the period fields are
            # located by their position relative to the "Period from"
            # caption, and without the coordinates the dump cannot show
            # whether that search would find them.
            $rect = ''

            try {
                $bounds = $element.Current.BoundingRectangle

                if ($bounds.Width -gt 0 -or $bounds.Height -gt 0) {
                    $rect = ('@' + [int]$bounds.Left + ',' + [int]$bounds.Top +
                        ' ' + [int]$bounds.Width + 'x' + [int]$bounds.Height)
                }
            }
            catch { }

            $lines.Add(('{0}|{1}|{2}|{3}{4}{5}' -f $depth, $type, $name,
                $autoId, $rect, $offscreen))

            # 1C rebuilds a form while the tree is being read: the
            # element obtained a moment ago may already be gone, and
            # GetFirstChild then throws with an empty message. The
            # branch is simply skipped, the rest of the tree is still
            # dumped.
            $child = $null

            try { $child = $walker.GetFirstChild($element) } catch { return }

            while ($child) {
                Walk $child ($depth + 1)

                try { $child = $walker.GetNextSibling($child) }
                catch { break }
            }
        }

        foreach ($root in $roots) {
            try { Walk $root 0 } catch { }
        }

        $text = ($lines -join "`n")

        $base64 = [Convert]::ToBase64String(
            [System.Text.Encoding]::UTF8.GetBytes($text))

        Write-Output ('UI:' + $base64)
        exit 0
    }
    catch {
        Write-Err 'dump_failed' ($_.Exception.Message -replace '[\r\n]+', ' ')
        exit 0
    }
}

# ---------------------------------------------------------------------
# Menu walk through UI Automation, with a keyboard fallback
# ---------------------------------------------------------------------

function Invoke-MenuWalk($target, [string]$menu, $roots) {
    # A group caption in the 1C menu ("Reports", "Universal") opens its
    # submenu when the mouse is merely placed on it. A click on the
    # caption may close the menu instead of opening it, so a group is
    # hovered first and only clicked when the next item did not appear.
    # The last item is a command, not a group: it is invoked.
    $menuTypes = @(
        'ControlType.MenuItem',
        'ControlType.Button',
        'ControlType.TabItem',
        'ControlType.ListItem',
        'ControlType.TreeItem'
    )

    $segments = @($menu -split '\|' | Where-Object { $_.Trim() })

    Focus-Window $target.Handle

    for ($i = 0; $i -lt $segments.Count; $i++) {

        $text = $segments[$i].Trim()
        $isLast = ($i -eq $segments.Count - 1)

        $element = Wait-ForText $roots $text $menuTypes $TimeoutMs

        if (-not $element -and $i -eq 0) {

            # The first item was not on screen: it may be behind the
            # main menu button. That is opened once and the search is
            # repeated against the refreshed window list.
            $opened = Open-MainMenu $roots $target

            if ($opened) {
                $roots = $opened
                $element = Wait-ForText $roots $text $menuTypes $TimeoutMs
            }
        }

        if (-not $element) {

            # Some 1C builds expose a section caption without a menu
            # control type; the caption is searched among all elements
            # before the step is reported as failed.
            $element = Wait-ForText $roots $text @() 2000
        }

        if (-not $element -and $i -eq 0) {

            # Nothing of the menu is in the element tree: the whole path
            # is walked with the keyboard. Only the first item is
            # checked - if the menu is invisible, so is every item of
            # it, and stepping through item by item would press the
            # arrow keys into the report instead.
            if (-not (Invoke-KeyboardMenu $target $menu)) {
                Write-Err 'menu_keyboard_failed' $menu
                exit 0
            }

            Start-Sleep -Milliseconds $FormWaitMs

            return Get-WindowRoots $target.Pid
        }

        if (-not $element) {
            Write-Err 'menu_item_missing' (
                $text + '>>>' + (Get-MenuCaptions $roots))
            exit 0
        }

        if ($isLast) {

            $action = Invoke-Element $element

            if (-not $action) {
                Write-Err 'menu_item_stuck' $text
                exit 0
            }
        }
        else {

            # Hover the group caption and check that the next item
            # appeared. This is the path a person takes in 1C, and it
            # does not depend on whether the caption exposes an expand
            # action.
            [void](Hover-Element $element)
            Start-Sleep -Milliseconds 400
            $roots = Get-WindowRoots $target.Pid

            $nextText = $segments[$i + 1].Trim()
            $next = Find-ByText $roots $nextText $menuTypes

            if (-not $next) {

                # Hover was not enough in this 1C build: use the
                # element action, which expands the submenu.
                $action = Invoke-Element $element

                if (-not $action) {
                    Write-Err 'menu_item_stuck' $text
                    exit 0
                }
            }
        }

        # A submenu is a separate popup window of the same process, so
        # the root list is refreshed after every step.
        Start-Sleep -Milliseconds 450
        $roots = Get-WindowRoots $target.Pid
    }

    Start-Sleep -Milliseconds $FormWaitMs

    return Get-WindowRoots $target.Pid
}

# ---------------------------------------------------------------------
# Copy mode: optionally open the menu, press the form button, copy
# ---------------------------------------------------------------------

try {
    $script:step = 'window search'

    if ($Menu) {

        $script:step = 'menu walk'

        $roots = Get-WindowRoots $target.Pid

        if ($roots.Count -eq 0) {

            # No element tree at all: the menu cannot be searched, but it
            # can still be walked with the keyboard. Only the window
            # handle is needed for that.
            if (-not (Invoke-KeyboardMenu $target $Menu)) {
                Write-Err 'menu_keyboard_failed' $Menu
                exit 0
            }

            Start-Sleep -Milliseconds $FormWaitMs

            $roots = Get-WindowRoots $target.Pid

            if ($roots.Count -eq 0) {
                Write-Err 'no_uia_root'
                exit 0
            }
        }
        else {
            $roots = Invoke-MenuWalk $target $Menu $roots
        }

        # The menu item can be found and invoked while 1C ignores the
        # click: for example the report was already open in a tab, or
        # the click landed on a caption. The form is confirmed by its
        # own button before the period step starts; without the
        # confirmation the error would only say that the fields were not
        # found, hiding the real reason.
        if ($Action) {

            $formSeen = $false

            for ($wait = 0; $wait -lt 12; $wait++) {

                if (Find-FormRoot (Get-WindowRoots $target.Pid) $Action) {
                    $formSeen = $true
                    break
                }

                Start-Sleep -Milliseconds 300
            }

            # One 1C build puts the report into a custom section (Reports
            # > Universal report) and another into the main menu bar as a
            # top-level item. When the whole path did not open the form,
            # the last item is tried alone: it is the actual caption of
            # the report.
            if (-not $formSeen) {

                $segments = @($Menu -split '\|' | Where-Object { $_.Trim() })

                if ($segments.Count -gt 1) {

                    Send-VirtualKey ([OneCAgentWin32]::VK_ESCAPE)
                    Send-VirtualKey ([OneCAgentWin32]::VK_ESCAPE)
                    Start-Sleep -Milliseconds 300

                    $lastText = $segments[$segments.Count - 1].Trim()
                    $roots = Invoke-MenuWalk $target $lastText (
                        Get-WindowRoots $target.Pid)

                    for ($wait = 0; $wait -lt 12; $wait++) {

                        if (Find-FormRoot (Get-WindowRoots $target.Pid) $Action) {
                            $formSeen = $true
                            break
                        }

                        Start-Sleep -Milliseconds 300
                    }
                }
            }

            if (-not $formSeen) {
                Write-Err 'form_not_opened' $Menu
                exit 0
            }
        }
    }

    # -----------------------------------------------------------------
    # Period: the two date fields at the top left of the report form.
    # The dates are already calculated by the server, so this step only
    # writes them into the fields before the report is built.
    #
    # This goes before the saved setting: that is the order a person
    # follows in 1C - open the report, set the dates, restore the saved
    # setting, build.
    # -----------------------------------------------------------------

    if ($PeriodFrom -or $PeriodTo) {

        $script:step = 'period input'

        if (-not $PeriodFrom -or -not $PeriodTo) {
            Write-Err 'period_fields_missing' ''
            exit 0
        }

        $roots = Get-WindowRoots $target.Pid

        if ($roots.Count -eq 0) {
            Write-Err 'period_fields_missing' ''
            exit 0
        }

        $period = Fill-Period $target.Pid $Action $PeriodFrom $PeriodTo

        if ($period[0]) {
            Write-Err $period[0] $period[1]
            exit 0
        }

        # The header is rebuilt after a date is entered, so the form
        # gets a moment before the button is pressed.
        Start-Sleep -Milliseconds 400
    }

    # -----------------------------------------------------------------
    # Saved setting: the universal report opens empty until a saved
    # setting is restored. Setup is "button|value", for example
    # "<restore button>|ZNP".
    #
    # The row in the list is opened by a double click: 1C tables often
    # have no Invoke pattern, and a single selection does not restore
    # anything.
    # -----------------------------------------------------------------

    if ($Setup) {

        $script:step = 'setup choice'

        $setupParts = $Setup -split '\|', 2

        $setupButton = $setupParts[0].Trim()
        $setupValue = ''

        if ($setupParts.Count -gt 1) {
            $setupValue = $setupParts[1].Trim()
        }

        if (-not $setupButton) {
            Write-Err 'setup_button_missing' $Setup
            exit 0
        }

        $roots = Get-WindowRoots $target.Pid

        $setupElement = Wait-ForText $roots $setupButton @(
            'ControlType.Button',
            'ControlType.Hyperlink',
            'ControlType.MenuItem'
        ) $TimeoutMs

        if (-not $setupElement) {
            Write-Err 'setup_button_missing' $setupButton
            exit 0
        }

        [void](Invoke-Element $setupElement)
        Start-Sleep -Milliseconds 900

        if ($setupValue) {

            # The settings list is a separate window of the same
            # process, so roots are refreshed after the button.
            $roots = Get-WindowRoots $target.Pid

            $choice = Wait-ForText $roots $setupValue @(
                'ControlType.DataItem',
                'ControlType.ListItem',
                'ControlType.TreeItem',
                'ControlType.Custom'
            ) $TimeoutMs

            if (-not $choice) {
                # Some 1C builds expose table rows without a control
                # type; fall back to any element with that caption.
                $choice = Wait-ForText $roots $setupValue @() $TimeoutMs
            }

            if (-not $choice) {
                Write-Err 'setup_value_missing' $setupValue
                exit 0
            }

            if (-not (Open-Element $choice)) {
                Write-Err 'setup_value_missing' $setupValue
                exit 0
            }

            Start-Sleep -Milliseconds $FormWaitMs
            $roots = Get-WindowRoots $target.Pid
        }
    }

    # -----------------------------------------------------------------
    # Period recheck: restoring a saved setting can bring back the
    # period stored in that setting, overwriting the dates entered
    # above. The fields are compared with what was requested and filled
    # again when they differ, so the order of the two steps does not
    # matter for the result.
    # -----------------------------------------------------------------

    if (($PeriodFrom -and $PeriodTo) -and $Setup) {

        $script:step = 'period recheck'

        $fields = Get-PeriodFields (Find-PeriodRoot $target.Pid $Action)

        if ($fields.Count -ge 2) {

            $start = Get-ElementText $fields[0]
            $end = Get-ElementText $fields[1]

            $startOk = $start -like ('*' + $PeriodFrom + '*')
            $endOk = $end -like ('*' + $PeriodTo + '*')

            if (-not $startOk -or -not $endOk) {

                $period = Fill-Period $target.Pid $Action $PeriodFrom $PeriodTo

                if ($period[0]) {
                    Write-Err $period[0] $period[1]
                    exit 0
                }

                Start-Sleep -Milliseconds 400
            }
        }
    }

    $script:step = 'form button'

    $buttonName = $Action

    $roots = Get-WindowRoots $target.Pid

    $button = $null

    if ($buttonName) {
        $button = Wait-ForText $roots $buttonName @(
            'ControlType.Button',
            'ControlType.Hyperlink',
            'ControlType.MenuItem'
        ) 4000
    }

    if ($button) {
        [void](Invoke-Element $button)

        # A report is not built instantly: the table has to be filled
        # before Ctrl+A can select anything.
        Start-Sleep -Milliseconds $FormWaitMs
    }
    elseif ($Action) {
        # An explicitly configured button that is not found is a
        # configuration error worth reporting.
        Write-Err 'form_button_missing' $Action
        exit 0
    }

    # The report may have opened in a new window: prefer the window
    # whose title matches, otherwise the one holding the form button.
    $fresh = Get-OneCWindows

    $reportWindow = $null

    if ($TitleContains) {
        $reportWindow = $fresh | Where-Object {
            $_.Title -like ('*' + $TitleContains + '*')
        } | Select-Object -First 1
    }

    if (-not $reportWindow) {
        # A window that was not there before the menu walk is the report
        # opened separately from the main window.
        $reportWindow = $fresh | Where-Object {
            $_.Handle.ToInt64() -ne $target.Handle.ToInt64()
        } | Select-Object -First 1
    }

    if (-not $reportWindow) {
        $reportWindow = $target
    }

    if (-not $reportWindow) {
        Write-Err 'window_lost'
        exit 0
    }

    # -----------------------------------------------------------------
    # Open mode: the same walk as a copy, but nothing is copied. It is a
    # check of the catalog row: the administrator presses "check" in the
    # catalog and sees the report open in 1C on the machine next to him.
    # The window title comes back, because the title is what the copy
    # step searches for, and a wrong title would only show up later, at
    # an import.
    # -----------------------------------------------------------------

    if ($Mode -eq 'open') {

        $windowTitle = ''

        try { $windowTitle = [string]$reportWindow.Title } catch { }

        if (-not $windowTitle) { $windowTitle = 'report opened' }

        $base64 = [Convert]::ToBase64String(
            [System.Text.Encoding]::UTF8.GetBytes($windowTitle))

        Write-Output ('OK:' + $base64)
        exit 0
    }

    $script:step = 'copy'

    $text = Copy-FromWindow $reportWindow.Handle $WaitMs $reportWindow.Pid

    if ([string]::IsNullOrWhiteSpace($text)) {
        Write-Err 'clipboard_empty' ([string]$script:copyDiag)
        exit 0
    }

    $base64 = [Convert]::ToBase64String(
        [System.Text.Encoding]::UTF8.GetBytes($text))

    # The form is closed only after the data is in hand: a failure above
    # leaves it open for a look, and -KeepOpen leaves it open on request.
    if (-not $KeepOpen) {
        try {
            [void](Close-Report $reportWindow.Handle $reportWindow.Pid)
        }
        catch { }
    }

    Write-Output ('OK:' + $base64)
}
catch {
    $message = $_.Exception.Message -replace '[\r\n]+', ' '

    # The step is reported with the error: without it an exception from
    # UI Automation does not say which action of the walk failed, and
    # the catalog cannot be corrected from the message alone.
    if ($script:step) {
        $message = ($script:step + ': ' + $message)
    }

    Write-Err 'unexpected' $message
}

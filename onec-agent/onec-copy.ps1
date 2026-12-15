# ---------------------------------------------------------------------
# 1C agent helper: opens a report through the 1C menu and copies it.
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
    [switch]$NoClick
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
     * Attaching the input queues of the calling thread and of the thread
     * that owns the foreground window lifts the restriction, so the call
     * is made in two steps and the result is checked against
     * GetForegroundWindow rather than trusted.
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
            BringWindowToTop(hWnd);
            SetForegroundWindow(hWnd);

            return GetForegroundWindow() == hWnd;
        }
        finally
        {
            if (attachedTarget)
            {
                AttachThreadInput(ownThread, targetThread, false);
            }

            if (attachedForeground)
            {
                AttachThreadInput(ownThread, foregroundThread, false);
            }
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

    $roots = @(Find-Descendants $AE::RootElement $TS::Children $condition)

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
    # The comma keeps a one element result an array: callers read
    # .Count and [0], and an unwrapped element has neither.
    return ,@(Find-Descendants $root $TS::Descendants $TRUE_COND)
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

        return @(Get-WindowRoots $target.Pid)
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
    if ([OneCAgentWin32]::IsIconic($handle)) {
        [void][OneCAgentWin32]::ShowWindow($handle, 9)
        Start-Sleep -Milliseconds 300
    }

    # A plain SetForegroundWindow is refused by Windows for a background
    # process: the window flashes and keeps its focus, so the keystrokes
    # reach the window the user was working in. ForceForeground lifts
    # the restriction, and a second attempt is made after the window is
    # restored from a minimized state.
    if (-not [OneCAgentWin32]::ForceForeground($handle)) {
        [void][OneCAgentWin32]::ShowWindow($handle, 9)
        Start-Sleep -Milliseconds 300
        [void][OneCAgentWin32]::ForceForeground($handle)
    }

    Start-Sleep -Milliseconds 250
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

function Copy-FromWindow([IntPtr]$handle, [int]$waitMs) {
    Focus-Window $handle

    if (-not $NoClick) {
        Click-WindowCenter $handle
    }

    # The clipboard is cleared first: without this an old clipboard
    # content would be returned as report data whenever Ctrl+C does not
    # reach the table, and the caller could not tell the two apart.
    Set-Clipboard -Value ''

    [System.Windows.Forms.SendKeys]::SendWait('^a')
    Start-Sleep -Milliseconds 250
    [System.Windows.Forms.SendKeys]::SendWait('^c')
    Start-Sleep -Milliseconds $waitMs

    return (Get-Clipboard -Raw)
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

function Get-PeriodFields($root) {
    # The period of a 1C report form is two date fields in its header,
    # for example "09.12.2026" and "10.12.2026". Their captions are
    # localised and their automation ids are not stable, but a field
    # that already shows a date is easy to recognise. Data rows also
    # contain dates, so only input controls are considered and they
    # are ordered from the top of the window: the period always sits
    # above the table.
    $found = @()

    foreach ($element in (Get-Elements $root)) {

        if (-not (Test-Visible $element)) { continue }

        $type = Get-ControlType $element

        if ($type -ne 'ControlType.Edit' -and
            $type -ne 'ControlType.Document' -and
            $type -ne 'ControlType.ComboBox') {
            continue
        }

        $text = Get-ElementText $element

        if ($text -notmatch '\d{1,2}\.\d{1,2}\.\d{4}') { continue }

        $top = 0
        $left = 0

        try {
            $rect = $element.Current.BoundingRectangle
            $top = [int]$rect.Top
            $left = [int]$rect.Left
        }
        catch { }

        $found += [pscustomobject]@{
            Element = $element
            Top = $top
            Left = $left
        }
    }

    # The comma keeps a one field result an array: the caller checks
    # Count and takes [0] and [1].
    return ,@($found | Sort-Object Top, Left | ForEach-Object { $_.Element })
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

function Set-DateValue($element, [string]$value) {
    # SetValue is the shortest way, but 1C sometimes accepts the call
    # without storing the value, so the field is read back and the
    # keyboard path is used when the value did not stick.
    $pattern = $null

    try {
        if ($element.TryGetCurrentPattern(
                [System.Windows.Automation.ValuePattern]::Pattern,
                [ref]$pattern)) {
            ([System.Windows.Automation.ValuePattern]$pattern).SetValue($value)
            Start-Sleep -Milliseconds 250

            $current = Get-ElementText $element

            if ($current -like ('*' + $value + '*')) { return 'value' }
        }
    }
    catch { }

    try {
        $element.SetFocus()
        Start-Sleep -Milliseconds 150

        # Select the old value first: typing without selecting would
        # insert digits into the existing date.
        [System.Windows.Forms.SendKeys]::SendWait('^a')
        Start-Sleep -Milliseconds 80
        [System.Windows.Forms.SendKeys]::SendWait($value)
        Start-Sleep -Milliseconds 80
        [System.Windows.Forms.SendKeys]::SendWait('{TAB}')
        Start-Sleep -Milliseconds 300

        $current = Get-ElementText $element

        if ($current -like ('*' + $value + '*')) { return 'keys' }

        return ''
    }
    catch { }

    return ''
}

function Find-PeriodRoot($processId, [string]$actionName) {
    # The form is located by its own button: with several 1C windows the
    # first one is often the main window, not the report form.
    $roots = @(Get-WindowRoots $processId)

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
    for ($attempt = 0; $attempt -lt 2; $attempt++) {

        $formRoot = Find-PeriodRoot $processId $actionName

        if (-not $formRoot) {
            return @('period_fields_missing', '')
        }

        $fields = @(Get-PeriodFields $formRoot)

        if ($fields.Count -lt 2) {
            Start-Sleep -Milliseconds 350
            continue
        }

        if (-not (Set-DateValue $fields[0] $from)) {
            Start-Sleep -Milliseconds 350
            continue
        }

        # The header was rebuilt: the fields are looked for again in a
        # fresh tree, not among the elements captured before the entry.
        $fields = @(Get-PeriodFields (Find-PeriodRoot $processId $actionName))

        if ($fields.Count -lt 2) {
            Start-Sleep -Milliseconds 350
            continue
        }

        if (-not (Set-DateValue $fields[1] $to)) {
            Start-Sleep -Milliseconds 350
            continue
        }

        return @('', '')
    }

    return @('period_fill_failed', ($from + ' - ' + $to))
}

function Find-ReportWindow($windows, [string]$title) {
    if ($title) {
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
        $roots = @(Get-WindowRoots $target.Pid)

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

            $lines.Add(('{0}|{1}|{2}|{3}{4}' -f $depth, $type, $name, $autoId, $offscreen))

            $child = $walker.GetFirstChild($element)

            while ($child) {
                Walk $child ($depth + 1)
                $child = $walker.GetNextSibling($child)
            }
        }

        foreach ($root in $roots) {
            Walk $root 0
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

            return ,@(Get-WindowRoots $target.Pid)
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
            $roots = @(Get-WindowRoots $target.Pid)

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
        $roots = @(Get-WindowRoots $target.Pid)
    }

    Start-Sleep -Milliseconds $FormWaitMs

    return ,@(Get-WindowRoots $target.Pid)
}

# ---------------------------------------------------------------------
# Copy mode: optionally open the menu, press the form button, copy
# ---------------------------------------------------------------------

try {
    $script:step = 'window search'

    if ($Menu) {

        $script:step = 'menu walk'

        $roots = @(Get-WindowRoots $target.Pid)

        if ($roots.Count -eq 0) {

            # No element tree at all: the menu cannot be searched, but it
            # can still be walked with the keyboard. Only the window
            # handle is needed for that.
            if (-not (Invoke-KeyboardMenu $target $Menu)) {
                Write-Err 'menu_keyboard_failed' $Menu
                exit 0
            }

            Start-Sleep -Milliseconds $FormWaitMs

            $roots = @(Get-WindowRoots $target.Pid)

            if ($roots.Count -eq 0) {
                Write-Err 'no_uia_root'
                exit 0
            }
        }
        else {
            $roots = @(Invoke-MenuWalk $target $Menu $roots)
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

        $roots = @(Get-WindowRoots $target.Pid)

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

        $roots = @(Get-WindowRoots $target.Pid)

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
            $roots = @(Get-WindowRoots $target.Pid)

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
            $roots = @(Get-WindowRoots $target.Pid)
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

        $fields = @(Get-PeriodFields (Find-PeriodRoot $target.Pid $Action))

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

    $roots = @(Get-WindowRoots $target.Pid)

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

    $text = Copy-FromWindow $reportWindow.Handle $WaitMs

    if ([string]::IsNullOrWhiteSpace($text)) {
        Write-Err 'clipboard_empty'
        exit 0
    }

    $base64 = [Convert]::ToBase64String(
        [System.Text.Encoding]::UTF8.GetBytes($text))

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

# The Lupa agent.
#
#   lupa agent --server http://lupa.internal:7400 --key KEY
#       Run once on a machine. It finds the programs running there; you connect them from the web screen.
#
#   lupa login --server http://lupa.internal:7400 --key KEY
#       Once per machine: remembers the server and the key (in $HOME/.lupa/config, readable only by you).
#
#   lupa run <command>
#       Start one program connected: for Python, containers, and anything that should be watched from its first moment.
#       The application is named after the current folder; use --app to choose another name.
#
#   lupa run java -jar orders.jar
#   lupa run --app orders uvicorn main:app --workers 4
#   lupa run --server http://lupa.internal:7400 --key KEY python app.py     (no login needed)
#
# It works for Java and for Python, and for a command that starts both: the part of the agent that
# lives inside each runtime is handed over through the environment, and whichever runtime starts
# picks up its own. Nothing is installed, and the program is started exactly as you wrote it.
# If something is missing, the program is still started, without Lupa, and one line says why.
# end-usage comment

Set-StrictMode -Version Latest

$argv = @($args)
$here = $PSScriptRoot
$version = '0.42.0'

function Write-Err([string]$Message) { [Console]::Error.WriteLine($Message) }
function Stop-Lupa([string]$Message, [int]$Code = 2) { Write-Err "lupa: $Message"; exit $Code }

function Show-Usage {
    foreach ($line in Get-Content $PSCommandPath) {
        if ($line.StartsWith('# end-usage')) { break }
        $line -replace '^# ?', ''
    }
    ''
    'Options for run, each also read from the environment:'
    '  --server URL   address of the Lupa server            LUPA_SERVER'
    "  --app NAME     name of the application in Lupa        LUPA_APP (default: the current folder's name)"
    '  --key KEY      the agent key the server printed       LUPA_AGENT_KEY'
    '  --mask a,b     more variable names to hide            LUPA_MASK'
    '  --commit SHA   the commit that is running             LUPA_COMMIT'
}

# The value that follows the option at $Index. PowerShell turns a,b into a separate args(array), so joining again
function Get-Value([int]$Index) {
    if ($Index + 1 -ge $argv.Count) { Stop-Lupa "$($argv[$Index]) needs a value" }
    @($argv[$Index + 1]) -join ','
}

function Test-Key([string]$Server, [string]$Key) {
    if (-not (Get-Command curl.exe -ErrorAction SilentlyContinue)) { return 'unknown' }
    $code = curl.exe -s -o NUL -m 8 -w '%{http_code}' -X POST -H "X-Lupa-Agent-Key: $Key" -d '{}' "$($Server.TrimEnd('/'))/agent/host"
    switch ($code) {
        { $_ -in '200', '400' } { return 'ok' }
        '401' { return 'wrong' }
        { $_ -in '000', '', $null } { return 'silent' }
        default { return 'other' }
    }
}

function Save-Config([string]$Config, [string]$Server, [string]$Key) {
    try {
        $ErrorActionPreference = 'Stop'

        #create
        $path = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Config)
        if (-not (Test-Path -LiteralPath $path)) {
            New-Item -ItemType File -Force $path | Out-Null
        }

        #additionally grant for S-1-5-18 - sytem and S-1-5-32-544 - administrator
        icacls.exe $path /reset | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'could not reset permissions' }

        $userSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        icacls.exe $path /inheritance:r /grant:r "*${userSid}:(R,W)" "*S-1-5-18:(F)" "*S-1-5-32-544:(F)" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'could not restrict access to the file' }        if ($LASTEXITCODE -ne 0) { throw 'could not restrict access to the file' }

        #edit
        [IO.File]::WriteAllLines($path, [string[]]@("server=$Server", "key=$Key"))
    }
    catch {
        Stop-Lupa "could not write $Config ($($_.Exception.Message))" 1
    }
}

$config = if ($env:LUPA_CONFIG) { $env:LUPA_CONFIG } else { Join-Path $HOME '.lupa\config' }
$saved = @{ server = ''; key = '' }
if (Test-Path $config) {
    foreach ($line in Get-Content $config) {
        $name, $value = $line -split '=', 2
        if ($name -in 'server', 'key') { $saved[$name] = $value }
    }
}

$command = if ($argv.Count) { [string]$argv[0] } else { '' }

switch -CaseSensitive ($command) {
    'run' { }
    'login' {
        $server = ''; $key = ''
        for ($i = 1; $i -lt $argv.Count; $i += 2) {
            switch -CaseSensitive ($argv[$i]) {
                '--server' { $server = Get-Value $i }
                '--key' { $key = Get-Value $i }
                default { Stop-Lupa "unknown option '$_' (use: lupa login --server URL --key KEY)" }
            }
        }
        if (-not $server -or -not $key) { Stop-Lupa 'give both --server and --key' }
        if ($server -cnotmatch '^https?://.') { Stop-Lupa 'the server address has to begin with http:// or https://, as in http://127.0.0.1:7400' }
        if ("$server$key" -match '[ ,"''$`;&|<>]') { Stop-Lupa 'the server and the key cannot contain spaces or special characters' }
        $answer = Test-Key $server $key
        if ($answer -eq 'wrong') {
            Stop-Lupa "the server at $server does not accept this key, so nothing was saved. The right one is in the server's output and in the file agent-key of its data folder." 1
        }
        Save-Config $config $server $key
        if ($answer -eq 'silent') { Write-Err "lupa: nothing answers at $server right now, so the key could not be checked." }
        if ($answer -eq 'other') { Write-Err "lupa: what answers at $server does not look like a Lupa server, so the key could not be checked." }
        "lupa: saved to $config. Now start a program with: lupa run <your usual command>"
        exit 0
    }
    'agent' {
        # The agent for this whole machine: it finds the programs running here and shows them in the
        # web screen, where you pick the ones to connect. Runs until stopped.
        $server = if ($env:LUPA_SERVER) { $env:LUPA_SERVER } else { $saved.server }
        $key = if ($env:LUPA_AGENT_KEY) { $env:LUPA_AGENT_KEY } else { $saved.key }
        for ($i = 1; $i -lt $argv.Count; $i += 2) {
            switch -CaseSensitive ($argv[$i]) {
                '--server' { $server = Get-Value $i }
                '--key' { $key = Get-Value $i }
                default { Stop-Lupa "unknown option '$_' (use: lupa agent --server URL --key KEY)" }
            }
        }
        if (-not (Get-Command java -ErrorAction SilentlyContinue)) { Stop-Lupa 'the agent needs a JDK (java was not found on the PATH)' 1 }
        java -jar "$here\lupa-agent.jar" host --server $server --key $key
        exit $LASTEXITCODE
    }
    { $_ -cin 'version', '--version' } { "lupa agent $version"; exit 0 }
    { $_ -cin 'help', '--help', '-h', '' } { Show-Usage; exit 0 }
    default { Stop-Lupa "unknown command '$command' (try: lupa help for more information)" }
}

# run: what "lupa login" saved is the fallback for anything not given here or in the environment.
$options = @{
    '--server' = if ($env:LUPA_SERVER) { $env:LUPA_SERVER } else { $saved.server }
    '--app'    = $env:LUPA_APP
    '--key'    = if ($env:LUPA_AGENT_KEY) { $env:LUPA_AGENT_KEY } else { $saved.key }
    '--mask'   = $env:LUPA_MASK
    '--commit' = $env:LUPA_COMMIT
}
$i = 1
while ($i -lt $argv.Count) {
    $arg = [string]$argv[$i]
    if ($options.ContainsKey($arg)) { $options[$arg] = Get-Value $i; $i += 2 }
    elseif ($arg -eq '--') { $i++; break }
    elseif ($arg.StartsWith('-')) { Stop-Lupa "unknown option '$arg'" }
    else { break }
}
if ($i -ge $argv.Count) { Stop-Lupa 'nothing to run. Put your usual command after run, for example: lupa run java -jar app.jar' }
$program = $argv[$i]
# joining back so that array is not treated as seperate args
$rest = @($argv | Select-Object -Skip ($i + 1) | ForEach-Object {
    if ($_ -is [array]) { $_ -join ',' } else { $_ }
})
if (-not (Get-Command $program -ErrorAction SilentlyContinue)) { Stop-Lupa "there is no program called '$program' here" 127 }

$server = [string]$options['--server']
$app = [string]$options['--app']
$key = [string]$options['--key']
$mask = [string]$options['--mask']
$commit = [string]$options['--commit']
if (-not $app) {
    $app = (Split-Path -Leaf (Get-Location).Path) -replace '[^A-Za-z0-9._-]', '-' -replace '^-+', ''
    if (-not $app) { $app = 'app' }
}

$why = ''
if (-not $server) { $why = 'no server address (use --server or LUPA_SERVER)' }
elseif ($server -cnotmatch '^https?://.') { $why = "the server address '$server' has to begin with http:// or https://, as in http://127.0.0.1:7400" }
if ($app -match '[^A-Za-z0-9._-]') { $why = 'the application name may only have letters, digits, dots, dashes and underscores' }
if ("$server$app$key$commit" -match '[ ,"'']' -or $mask -match '[ "'']') { $why = 'settings cannot contain spaces, commas or quotes' }
if ($here.Contains(' ')) { $why = "the agent's folder has a space in its path ($here)" }
if ($why) {
    Write-Err "[lupa] Lupa is off: $why. Starting the program without it."
    & $program @rest
    exit $LASTEXITCODE
}

# Changes to $env: outlive a script, so remember the old values and put them back afterwards.
$names = 'JAVA_TOOL_OPTIONS', 'PYTHONPATH', 'LUPA_AUTOSTART', 'LUPA_SERVER', 'LUPA_APP', 'LUPA_AGENT_KEY', 'LUPA_MASK', 'LUPA_COMMIT'
$old = @{}
foreach ($name in $names) { $old[$name] = [Environment]::GetEnvironmentVariable($name) }

$code = 1
try {
    if (Test-Path "$here\lupa-agent.jar") {
        $agentOptions = "server=$server,app=$app,stderr=off"
        if ($mask) { $agentOptions += ",mask=$($mask -replace ',', ':')" }
        if ($commit) { $agentOptions += ",commit=$commit" }
        $env:JAVA_TOOL_OPTIONS = "-javaagent:$here\lupa-agent.jar=$agentOptions $env:JAVA_TOOL_OPTIONS".Trim()
    }

    if (Test-Path "$here\python\lupa_agent" -PathType Container) {
        $paths = "$here\python\lupa_agent\boot", "$here\python", $env:PYTHONPATH | Where-Object { $_ }
        $env:PYTHONPATH = $paths -join ';'
        $env:LUPA_AUTOSTART = '1'
    }
    $env:LUPA_SERVER = $server
    $env:LUPA_APP = $app
    $env:LUPA_AGENT_KEY = $key
    if ($mask) { $env:LUPA_MASK = $mask }
    if ($commit) { $env:LUPA_COMMIT = $commit }

    & $program @rest
    $code = $LASTEXITCODE
}
finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $old[$name]) }
}
exit $code
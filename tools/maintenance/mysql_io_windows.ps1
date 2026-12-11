param(
    [Parameter(Mandatory = $true)][DateTimeOffset]$StartUtc,
    [Parameter(Mandatory = $true)][DateTimeOffset]$EndUtc
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
if (($EndUtc - $StartUtc).TotalSeconds -le 0 -or ($EndUtc - $StartUtc).TotalSeconds -gt 86400) {
    throw 'Use a positive fault window no longer than 24 hours'
}

function Read-ProcessIdentity {
    $service = Get-CimInstance -ClassName Win32_Service -Filter "Name='MySQL'"
    $processes = @(Get-CimInstance -ClassName Win32_Process -Filter "Name='mysqld.exe'" | ForEach-Object {
        [ordered]@{ processId = [int]$_.ProcessId; parentProcessId = [int]$_.ParentProcessId
            createdAtUtc = $_.CreationDate.ToUniversalTime().ToString('o') }
    })
    return [ordered]@{ service = [ordered]@{ name = $service.Name; state = $service.State
            processId = [int]$service.ProcessId; startMode = $service.StartMode; exitCode = [int]$service.ExitCode }
        processes = $processes }
}

function Event-Fields($Event) {
    $fields = @{}
    $document = [xml]$Event.ToXml()
    foreach ($item in $document.SelectNodes("/*[local-name()='Event']/*[local-name()='EventData']/*[local-name()='Data']")) {
        $name = $item.GetAttribute('Name')
        if ($name) { $fields[$name] = $item.InnerText }
    }
    return $fields
}

function Read-FaultLog([string]$Name) {
    $result = [ordered]@{ name = $Name; queryComplete = $false; enabledNow = $null; events = @(); selectedCount = 0 }
    try {
        $information = Get-WinEvent -ListLog $Name -ErrorAction Stop
        $result.enabledNow = $information.IsEnabled
        $filter = @{ LogName = $Name; StartTime = $StartUtc.LocalDateTime; EndTime = $EndUtc.LocalDateTime }
        if ($Name -eq 'Security') { $filter.Id = @(4688, 4689) }
        try {
            $events = @(Get-WinEvent -FilterHashtable $filter -MaxEvents 4097 -ErrorAction Stop)
        } catch {
            if ($_.FullyQualifiedErrorId -notlike 'NoMatchingEventsFound*') { throw }
            $events = @()
        }
        if ($events.Count -gt 4096) { throw 'Fault event query exceeded its fixed event budget' }
        $selected = @()
        foreach ($event in $events) {
            $provider = $event.ProviderName
            $id = [int]$event.Id
            $fields = Event-Fields $event
            $row = [ordered]@{ timeUtc = $event.TimeCreated.ToUniversalTime().ToString('o')
                provider = $provider; id = $id; recordId = [long]$event.RecordId }
            if ($provider -eq 'Application Error' -and $id -eq 1000 -and $fields['AppName'] -eq 'mysqld.exe') {
                $row.kind = 'mysql-crash'
                foreach ($key in @('AppVersion', 'ExceptionCode', 'FaultingOffset')) {
                    if ($fields.ContainsKey($key) -and $fields[$key] -match '^[0-9A-Fa-f.x]+$') { $row[$key] = $fields[$key] }
                }
                if ($fields.ContainsKey('ProcessId') -and $fields.ProcessId -match '^(0x[0-9a-fA-F]+|[0-9]+)$') {
                    $row.processId = if ($fields.ProcessId.StartsWith('0x')) { [Convert]::ToInt64($fields.ProcessId.Substring(2), 16) } else { [long]$fields.ProcessId }
                }
            } elseif ($provider -eq 'Windows Error Reporting' -and $id -eq 1001 -and $fields['P1'] -eq 'mysqld.exe') {
                $row.kind = 'mysql-wer'
                foreach ($key in @('P2', 'P7', 'P8')) {
                    if ($fields.ContainsKey($key) -and $fields[$key] -match '^[0-9A-Fa-f.x]+$') { $row[$key] = $fields[$key] }
                }
            } elseif ($provider -eq 'Service Control Manager' -and $id -in @(7031, 7034, 7035, 7036, 7040) -and
                $fields.ContainsKey('param1') -and $fields.param1 -in @('MySQL', 'mysqlzt')) {
                $row.kind = 'mysql-service-event'
                $row.service = $fields.param1
            } elseif ($Name -eq 'System' -and $provider -match '^(disk|Ntfs|Microsoft-Windows-Ntfs|storahci|stornvme|volmgr|volsnap|Microsoft-Windows-StorPort)$') {
                $row.kind = 'storage-event'
                $row.level = $event.Level
            } elseif ($Name -eq 'Microsoft-Windows-Windows Defender/Operational' -and $id -in @(1000, 1001, 1116, 1117, 5007)) {
                $row.kind = 'defender-event'
            } elseif ($Name -eq 'Security' -and $id -in @(4688, 4689)) {
                $key = if ($id -eq 4688) { 'NewProcessName' } else { 'ProcessName' }
                if (-not $fields.ContainsKey($key) -or $fields[$key] -notmatch '(?i)(?:^|\\)mysqld\.exe$') { continue }
                $row.kind = 'mysql-process-event'
            } elseif ($Name -eq 'Microsoft-Windows-TaskScheduler/Operational') {
                if (-not $fields.ContainsKey('TaskName') -or $fields.TaskName -notmatch '(?i)gying') { continue }
                $row.kind = 'project-task-event'
            } else { continue }
            $selected += $row
        }
        $result.events = $selected
        $result.selectedCount = $selected.Count
        $result.queryComplete = $true
        if (-not $information.IsEnabled) { $result.coverage = 'disabled-now-historical-coverage-not-proven' }
    } catch {
        $result.failureType = $_.Exception.GetType().Name
        $result.queryComplete = $false
    }
    return $result
}

$before = Read-ProcessIdentity
$logs = @('System', 'Application', 'Microsoft-Windows-Windows Defender/Operational',
    'Microsoft-Windows-TaskScheduler/Operational', 'Security') | ForEach-Object { Read-FaultLog $_ }
$after = Read-ProcessIdentity
$same = (ConvertTo-Json -InputObject $before -Depth 6 -Compress) -eq (ConvertTo-Json -InputObject $after -Depth 6 -Compress)
$boot = Get-CimInstance -ClassName Win32_OperatingSystem
[ordered]@{ collectedAt = [DateTimeOffset]::UtcNow.ToString('o'); startUtc = $StartUtc.UtcDateTime.ToString('o')
    endUtc = $EndUtc.UtcDateTime.ToString('o'); bootTimeUtc = $boot.LastBootUpTime.ToUniversalTime().ToString('o')
    before = $before; after = $after; productionIdentityUnchanged = $same; productionChanged = $false; logs = @($logs)
    limitations = @('Only selected typed event fields are exported; no messages, commands, accounts or credentials',
        'A disabled or inaccessible log is unknown coverage, not evidence of zero process or task activity',
        'Process events do not identify which thread or application cancelled an I/O request') } |
    ConvertTo-Json -Depth 10 -Compress

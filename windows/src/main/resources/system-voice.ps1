$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Speech
$synth = New-Object System.Speech.Synthesis.SpeechSynthesizer
$voices = @($synth.GetInstalledVoices() | Where-Object Enabled | ForEach-Object VoiceInfo |
    Sort-Object @{ Expression = { if ($_.Culture.Name -like 'zh-*') { 0 } else { 1 } } }, Name)
if ($voices.Count -eq 0) { throw 'No installed Windows speech voices' }
function Encode([string] $value) {
    [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($value))
}
function Decode([string] $value) {
    [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($value))
}
[Console]::WriteLine((Encode (($voices | ForEach-Object { $_.Culture.Name + [char]9 + $_.Name }) -join [char]10)))
try {
    while ($null -ne ($request = [Console]::ReadLine())) {
        try {
            $fields = $request.Split(' ')
            $index = [int]$fields[0]
            $synth.SelectVoice($voices[$index].Name)
            $synth.SetOutputToWaveFile((Decode $fields[1]))
            try { $synth.Speak((Decode $fields[2])) }
            finally { $synth.SetOutputToNull() }
            [Console]::WriteLine('OK')
        } catch {
            [Console]::WriteLine('ERROR ' + (Encode $_.Exception.Message))
        }
    }
} finally { $synth.Dispose() }

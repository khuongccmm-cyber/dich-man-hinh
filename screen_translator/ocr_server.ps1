[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics, ContentType=WindowsRuntime]
$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType=WindowsRuntime]
$null = [Windows.Globalization.Language, Windows.Globalization, ContentType=WindowsRuntime]

$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]

function Await($WinRtTask, $ResultType) {
    $asTask = $asTaskGeneric.MakeGenericMethod($ResultType)
    $netTask = $asTask.Invoke($null, @($WinRtTask))
    $netTask.Wait(-1) | Out-Null
    $netTask.Result
}

$engineCache = @{}

function Get-OcrEngine([string]$Lang) {
    $key = if ($Lang) { $Lang } else { "auto" }
    if ($engineCache.ContainsKey($key)) {
        return $engineCache[$key]
    }
    $eng = $null
    if ($key -ne "auto") {
        $language = New-Object Windows.Globalization.Language($key)
        if ([Windows.Media.Ocr.OcrEngine]::IsLanguageSupported($language)) {
            $eng = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($language)
        }
    }
    if (-not $eng) {
        $eng = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()
    }
    if ($eng) {
        $engineCache[$key] = $eng
    }
    return $eng
}

# Pre-warm default engine
$null = Get-OcrEngine "auto"

# Signal ready
Write-Output "READY"
[Console]::Out.Flush()

while ($null -ne ($line = [Console]::In.ReadLine())) {
    if ($line -eq "EXIT") { break }
    $parts = $line -split "\|", 2
    if ($parts.Count -lt 2) { continue }
    $imgPath = $parts[0]
    $lang = $parts[1]
    try {
        $fullPath = [System.IO.Path]::GetFullPath($imgPath)
        $file = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($fullPath)) ([Windows.Storage.StorageFile])
        $stream = Await ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
        $decoder = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
        $bitmap = Await ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
        $stream.Dispose()

        $engine = Get-OcrEngine $lang
        if (-not $engine) {
            Write-Output '{"error":"No OCR language pack available","text":"","lines":[]}'
            [Console]::Out.Flush()
            continue
        }

        $ocrResult = Await ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])

        $lines = @()
        foreach ($l in $ocrResult.Lines) {
            $words = $l.Words
            if ($words.Count -eq 0) { continue }
            $minX = [double]::PositiveInfinity
            $minY = [double]::PositiveInfinity
            $maxX = 0.0
            $maxY = 0.0
            foreach ($w in $words) {
                $r = $w.BoundingRect
                if ($r.X -lt $minX) { $minX = $r.X }
                if ($r.Y -lt $minY) { $minY = $r.Y }
                if (($r.X + $r.Width) -gt $maxX) { $maxX = $r.X + $r.Width }
                if (($r.Y + $r.Height) -gt $maxY) { $maxY = $r.Y + $r.Height }
            }
            $lines += [ordered]@{
                text = $l.Text
                x = [math]::Round($minX, 1)
                y = [math]::Round($minY, 1)
                w = [math]::Round($maxX - $minX, 1)
                h = [math]::Round($maxY - $minY, 1)
            }
        }

        $output = [ordered]@{
            text = $ocrResult.Text
            lines = $lines
        }
        Write-Output ($output | ConvertTo-Json -Depth 4 -Compress)
    } catch {
        $errMsg = $_.Exception.Message -replace '"', "'"
        Write-Output ('{"error":"' + $errMsg + '","text":"","lines":[]}')
    }
    [Console]::Out.Flush()
}

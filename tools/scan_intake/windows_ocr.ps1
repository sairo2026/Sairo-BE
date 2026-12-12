param([string]$ImagePath, [switch]$Server)
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]
$null = [Windows.Storage.Streams.IRandomAccessStream, Windows.Storage.Streams, ContentType=WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics.Imaging, ContentType=WindowsRuntime]
$null = [Windows.Graphics.Imaging.SoftwareBitmap, Windows.Graphics.Imaging, ContentType=WindowsRuntime]
$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType=WindowsRuntime]
$null = [Windows.Globalization.Language, Windows.Foundation, ContentType=WindowsRuntime]

$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.IsGenericMethod -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
} | Select-Object -First 1
function Receive-WinRt($Operation, [type]$ResultType) {
    $task = $asTask.MakeGenericMethod($ResultType).Invoke($null, @($Operation))
    return $task.GetAwaiter().GetResult()
}

$language = [Windows.Globalization.Language]::new('ko')
$engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($language)
if ($null -eq $engine) {
    if ($Server) {
        [Console]::WriteLine('{"error":"OCR_KOREAN_LANGUAGE_MISSING"}')
        exit 2
    }
    throw 'OCR_KOREAN_LANGUAGE_MISSING'
}
function Read-Page([string]$InputImage) {
    $file = Receive-WinRt ([Windows.Storage.StorageFile]::GetFileFromPathAsync($InputImage)) ([Windows.Storage.StorageFile])
    $stream = Receive-WinRt ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
    try {
        $decoder = Receive-WinRt ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
        if ([Math]::Max($decoder.PixelWidth, $decoder.PixelHeight) -gt [Windows.Media.Ocr.OcrEngine]::MaxImageDimension) {
            throw 'Image exceeds Windows OCR dimension limit.'
        }
        $bitmap = Receive-WinRt ($decoder.GetSoftwareBitmapAsync([Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8,
            [Windows.Graphics.Imaging.BitmapAlphaMode]::Premultiplied)) ([Windows.Graphics.Imaging.SoftwareBitmap])
        try {
            $result = Receive-WinRt ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
            $lines = @($result.Lines | ForEach-Object {
                $line = $_
                $words = @($line.Words | ForEach-Object {
                    $rect = $_.BoundingRect
                    [ordered]@{ text=$_.Text; box=@($rect.X,$rect.Y,$rect.Width,$rect.Height) }
                })
                [ordered]@{ text=$line.Text; words=$words }
            })
            $lines
        } finally { $bitmap.Dispose() }
    } finally { $stream.Dispose() }
}

if ($Server) {
    [Console]::WriteLine('{"ready":true}')
    while ($null -ne ($request = [Console]::ReadLine())) {
        try {
            $image = ConvertFrom-Json -InputObject $request
            $response = @{ lines = @(Read-Page $image) }
            [Console]::WriteLine((ConvertTo-Json -Depth 7 -Compress -InputObject $response))
        } catch {
            [Console]::WriteLine('{"error":"OCR_ENGINE_FAILED"}')
        }
    }
} else {
    ConvertTo-Json -Depth 7 -Compress -InputObject @(Read-Page $ImagePath)
}

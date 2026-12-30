param([switch]$Test)
$ErrorActionPreference = 'Stop'
Push-Location -LiteralPath $PSScriptRoot
try {
    $fx="$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319"
    Add-Type -AssemblyName System.Drawing
    $bitmap = [Drawing.Bitmap]::new(256,256)
    $g = [Drawing.Graphics]::FromImage($bitmap)
    $g.SmoothingMode = 'AntiAlias'
    $form = [Drawing.Drawing2D.GraphicsPath]::new()
    $form.AddArc(0,0,128,128,180,90)
    $form.AddArc(127,0,128,128,270,90)
    $form.AddArc(127,127,128,128,0,90)
    $form.AddArc(0,127,128,128,90,90)
    $form.CloseFigure()
    $blue = [Drawing.SolidBrush]::new([Drawing.Color]::FromArgb(36,92,223))
    $g.FillPath($blue,$form)
    $g.FillPolygon([Drawing.Brushes]::White,[Drawing.Point[]]@(
        [Drawing.Point]::new(40,120),[Drawing.Point]::new(210,42),
        [Drawing.Point]::new(150,215),[Drawing.Point]::new(114,143)))
    $pen = [Drawing.Pen]::new($blue,14)
    $pen.EndCap='Round'
    $g.DrawLine($pen,108,150,165,92)
    $buffer = [IO.MemoryStream]::new()
    $bitmap.Save($buffer,[Drawing.Imaging.ImageFormat]::Png)
    $bmp = $buffer.ToArray()
    $writer = [IO.BinaryWriter]::new([IO.File]::Create((Join-Path $PSScriptRoot "plane.ico")))
    $writer.Write([byte[]](0,0,1,0,1,0,0,0,0,0,1,0,32,0))
    $writer.Write([int]$bmp.Length)
    $writer.Write([int]22)
    $writer.Write($bmp)
    $writer.Dispose()
    $buffer.Dispose()
    $g.Dispose()
    $pen.Dispose()
    $form.Dispose()
    $bitmap.Dispose()
    $blue.Dispose()
    $opts=@('/nologo','/optimize+','/langversion:5','/codepage:65001','/platform:anycpu',
        '/win32icon:plane.ico','/win32manifest:App.manifest','/resource:Main.xaml,Main.xaml',
        "/r:$fx\WPF\PresentationCore.dll","/r:$fx\WPF\PresentationFramework.dll","/r:$fx\WPF\WindowsBase.dll",
        "/r:$fx\System.Xaml.dll")
    if ($Test) {
        [IO.Directory]::CreateDirectory((Join-Path $PSScriptRoot '..\..\..\.local')) | Out-Null
        $opts+=@('/target:exe','/main:LanDrop.Checks','/out:..\..\..\.local\LanDropChecks.exe','Checks.cs')
    } else {
        $opts+=@('/target:winexe','/main:LanDrop.Program','/out:..\..\轻传.exe')
    }
    & "$fx\csc.exe" @opts Main.cs PhonePage.cs Qr.cs TransferServer.cs
    if ($LASTEXITCODE -ne 0) {throw "C# compile failed."}
} finally { Pop-Location }

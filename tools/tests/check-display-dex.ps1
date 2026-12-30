#Requires -Version 7.0
# Run from the project root:
# pwsh -File tools/tests/check-display-dex.ps1 dist/Shijia-0.4.3.apk
# Read actual DEX definitions in the final APK. A string, a method reference or
# an old build's mapping.txt is insufficient evidence that R8 kept an entry.
[CmdletBinding()]
param([Parameter(Mandatory, Position=0)][string]$Apk)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

# DEX access flags: public=1, private=2, static=8, native=0x100, constructor=0x10000.
# Exclude the unrelated FINAL and SYNCHRONIZED bits from the comparison.
$expected = @{
    'Lcn/bijia/app/display/MallDisplayMain;' = @{
        'main([Ljava/lang/String;)V' = 9
    }
    'Lcn/bijia/app/display/MallDisplayService;' = @{
        '<init>(Landroid/content/Context;)V' = 0x10001
    }
    'Lcn/bijia/app/display/LocalLinkService;' = @{
        '<init>()V' = 0x10001
        'onBind(Landroid/content/Intent;)Landroid/os/IBinder;' = 1
    }
    'Lcn/bijia/app/display/PairingReply;' = @{
        '<init>()V' = 0x10001
        'onReceive(Landroid/content/Context;Landroid/content/Intent;)V' = 1
    }
    'Lcn/bijia/app/display/PairingProgress;' = @{
        '<init>()V' = 0x10001
        'onStartCommand(Landroid/content/Intent;II)I' = 1
    }
    'Lorg/conscrypt/OpenSSLProvider;' = @{ '<init>()V' = 0x10001 }
    'Lorg/conscrypt/Conscrypt;' = @{
        'exportKeyingMaterial(Ljavax/net/ssl/SSLSocket;Ljava/lang/String;[BI)[B' = 9
    }
    'Lorg/conscrypt/NativeCrypto;' = @{
        'SSL_export_keying_material(JLorg/conscrypt/NativeSsl;[B[BI)[B' = 0x109
    }
    'Lio/github/muntashirakon/crypto/spake2/Spake2Context;' = @{
        'allocNewContext(I[B[B)J' = 0x10a
        'generateMessage(J[B)[B' = 0x10a
        'processMessage(J[B)[B' = 0x10a
        'destroy(J)V' = 0x10a
    }
}

function Read-DexUInt32([int]$Offset) { [BitConverter]::ToUInt32($dex, $Offset) }
function Read-DexUInt16([int]$Offset) { [BitConverter]::ToUInt16($dex, $Offset) }

function Read-DexUleb128([ref]$Cursor) {
    $value = 0L
    for ($shift = 0; $shift -le 28; $shift += 7) {
        $b = $dex[$Cursor.Value]
        $Cursor.Value++
        $value = $value -bor ([long]($b -band 127) -shl $shift)
        if (($b -band 128) -eq 0) { return $value }
    }
    throw 'Invalid DEX integer'
}

function Read-DexName([int]$Index) {
    $start = Read-DexUInt32 ($strings + 4 * $Index)
    $null = Read-DexUleb128 ([ref]$start)
    $end = [Array]::IndexOf($dex, [byte]0, [int]$start)
    # All required class descriptors and methods use the ASCII subset of MUTF-8.
    [Text.Encoding]::ASCII.GetString($dex, $start, $end - $start)
}

function Read-DexType([int]$Index) {
    Read-DexName (Read-DexUInt32 ($types + 4 * $Index))
}

function Read-DexSignature([int]$Index, [int]$Owner) {
    $method = $methods + 8 * $Index
    if ((Read-DexUInt16 $method) -ne $Owner) { throw 'Unexpected DEX method owner' }
    $name = Read-DexName (Read-DexUInt32 ($method + 4))
    $proto = $protos + 12 * (Read-DexUInt16 ($method + 2))
    $result = Read-DexType (Read-DexUInt32 ($proto + 4))
    $list = Read-DexUInt32 ($proto + 8)
    $parameters = ''
    if ($list) {
        $count = Read-DexUInt32 $list
        for ($k = 0; $k -lt $count; $k++) {
            $parameters += Read-DexType (Read-DexUInt16 ($list + 4 + 2 * $k))
        }
    }
    "$name($parameters)$result"
}

function Test-DexDefinitions([byte[]]$dex) {
    if ([Text.Encoding]::ASCII.GetString($dex, 0, 4) -cne "dex`n" -or
        (Read-DexUInt32 32) -ne $dex.Length -or (Read-DexUInt32 40) -ne 0x12345678) {
        throw 'Unsupported or invalid DEX header'
    }
    $strings = Read-DexUInt32 60
    $types = Read-DexUInt32 68
    $protos = Read-DexUInt32 76
    $methods = Read-DexUInt32 92
    $classCount = Read-DexUInt32 96
    $classes = Read-DexUInt32 100
    for ($i = 0; $i -lt $classCount; $i++) {
        $definition = $classes + 32 * $i
        $typeId = Read-DexUInt32 $definition
        $class = Read-DexType $typeId
        if ($expected.Keys -cnotcontains $class) { continue }
        if (!$seen.Add($class)) { throw "Duplicate class $class" }
        if (!((Read-DexUInt32 ($definition + 4)) -band 1)) { throw "Non-public class $class" }
        $cursor = Read-DexUInt32 ($definition + 24)
        if (!$cursor) { throw "Missing class data $class" }
        $fields = (Read-DexUleb128 ([ref]$cursor)) + (Read-DexUleb128 ([ref]$cursor))
        $direct = Read-DexUleb128 ([ref]$cursor)
        $virtual = Read-DexUleb128 ([ref]$cursor)
        for ($j = 0; $j -lt $fields * 2; $j++) { $null = Read-DexUleb128 ([ref]$cursor) }
        # Each encoded_method list starts its own cumulative method index.
        foreach ($size in @($direct, $virtual)) {
            $index = 0
            for ($j = 0; $j -lt $size; $j++) {
                $index += Read-DexUleb128 ([ref]$cursor)
                $flags = Read-DexUleb128 ([ref]$cursor)
                $code = Read-DexUleb128 ([ref]$cursor)
                $signature = Read-DexSignature $index $typeId
                if ($expected[$class].Keys -cnotcontains $signature) { continue }
                $label = "$class->$signature"
                if (($flags -band 0x1050f) -ne $expected[$class][$signature]) {
                    throw "Invalid DEX access flags $flags for $label"
                }
                if ($flags -band 0x100) {
                    if ($code) { throw "Unexpected DEX body on native method $label" }
                } else {
                    if (!$code -or $code % 4) { throw "Missing DEX method body $label" }
                    $units = Read-DexUInt32 ($code + 12)
                    if (!$units -or $code + 16 + 2L * $units -gt $dex.Length) { throw "Bad code item $label" }
                }
                $expected[$class].Remove($signature)
                Write-Output "PASS $label"
            }
        }
    }
}

$seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $Apk).Path)
try {
    $entries = @($zip.Entries | Where-Object { $_.FullName -cmatch '^classes(?:[2-9]|[1-9][0-9]+)?\.dex$' })
    if (!$zip.GetEntry('classes.dex')) { throw 'No primary DEX file' }
    foreach ($entry in $entries) {
        $source = $entry.Open()
        $buffer = [IO.MemoryStream]::new()
        try {
            $source.CopyTo($buffer)
            Test-DexDefinitions $buffer.ToArray()
        } finally {
            $source.Dispose()
            $buffer.Dispose()
        }
    }
    foreach ($class in $expected.Keys) {
        if ($expected[$class].Count) { throw "Missing $class $($expected[$class].Keys -join ', ')" }
    }
    foreach ($name in 'libconscrypt_jni.so', 'libspake2.so') {
        $library = $zip.GetEntry("lib/arm64-v8a/$name")
        if (!$library -or !$library.Length) { throw "Missing ARM64 library $name" }
    }
    Write-Output "PASS $Apk ($($entries.Count) DEX files, $($seen.Count) classes, both ARM64 dependencies)"
} finally {
    $zip.Dispose()
}

# UI-audit Grabbit: разметка и векторные иконки.
# Запуск из корня репозитория: pwsh -NoProfile -File .github/scripts/ui_audit.ps1
# Пустые секции — норма (нарушений нет). Ложные срабатывания см. docs/ui-audit-2026-11-22.md.
$ErrorActionPreference = 'Stop'
$res = 'app/src/main/res'
$androidNs = 'http://schemas.android.com/apk/res/android'

Write-Host '=== 1. Круглая рябь (borderless) на квадратных элементах ==='
Get-ChildItem $res\layout -Filter *.xml | ForEach-Object {
    $m = Select-String -Path $_.FullName -Pattern 'selectableItemBackgroundBorderless'
    if ($m) { "$($_.Name): $($m.Count) шт. (строки $($m.LineNumber -join ','))" }
}

Write-Host "`n=== 2. Стили Widget.MaterialComponents (CAPS по умолчанию) ==="
Get-ChildItem $res\layout -Filter *.xml | ForEach-Object {
    $m = Select-String -Path $_.FullName -Pattern 'Widget\.MaterialComponents'
    if ($m) { "$($_.Name): строки $($m.LineNumber -join ',')" }
}

Write-Host "`n=== 3. Захардкоженные тексты в layout (не @string) ==="
Get-ChildItem $res\layout -Filter *.xml | ForEach-Object {
    $m = Select-String -Path $_.FullName -Pattern 'android:text="[A-Za-zА-Яа-я0-9]'
    if ($m) { "$($_.Name): строки $($m.LineNumber -join ',')" }
}

Write-Host "`n=== 4. Картинки без contentDescription ==="
Get-ChildItem $res\layout -Filter *.xml | ForEach-Object {
    $xml = [xml](Get-Content -Raw $_.FullName)
    $nodes = $xml.SelectNodes('//*[local-name()="ImageView" or local-name()="ImageButton"]')
    foreach ($n in $nodes) {
        $cd = $n.GetAttribute('contentDescription', $androidNs)
        $ifa = $n.GetAttribute('importantForAccessibility', $androidNs)
        if (-not $cd -and $ifa -ne 'no') { "$($_.Name): <$($n.LocalName)> без contentDescription" }
    }
}

Write-Host "`n=== 5. Кликабельные элементы меньше 48dp ==="
Get-ChildItem $res\layout -Filter *.xml | ForEach-Object {
    $xml = [xml](Get-Content -Raw $_.FullName)
    $nsm = New-Object System.Xml.XmlNamespaceManager($xml.NameTable)
    $nsm.AddNamespace('a', $androidNs)
    $nodes = $xml.SelectNodes('//*[@a:clickable="true" or contains(@a:background,"selectableItemBackground") or contains(@a:foreground,"selectableItemBackground")]', $nsm)
    foreach ($n in $nodes) {
        $w = $n.GetAttribute('layout_width', $androidNs)
        $h = $n.GetAttribute('layout_height', $androidNs)
        $dp = { param($v) if ($v -match '^(\d+)dp$') { [int]$Matches[1] } else { 99 } }
        if ((& $dp $w) -lt 48 -or (& $dp $h) -lt 48) { "$($_.Name): $($n.LocalName) ${w}x${h}" }
    }
}

Write-Host "`n=== 6. Дубли pathData среди иконок ==="
$paths = @{}
Get-ChildItem $res\drawable -Filter ic_*.xml | ForEach-Object {
    $xml = [xml](Get-Content -Raw $_.FullName)
    foreach ($p in $xml.SelectNodes('//*[local-name()="path"]')) {
        $d = $p.GetAttribute('pathData', $androidNs)
        if ($d) {
            $key = $d.Trim()
            if ($paths.ContainsKey($key)) { "ДУБЛЬ: $($_.Name) == $($paths[$key])" }
            else { $paths[$key] = $_.Name }
        }
    }
}

# ---------- Трассировка векторов ----------

function Trace-Sub([string]$sub) {
    $tokens = [regex]::Matches($sub, '([A-Za-z])|(-?\d*\.?\d+(?:[eE][-+]?\d+)?)')
    $pts = [System.Collections.Generic.List[double]]::new()
    $x = 0.0; $y = 0.0
    $cmd = $null; $nums = [System.Collections.Generic.List[double]]::new()

    function Emit([System.Collections.Generic.List[double]]$pts, [ref]$xr, [ref]$yr, [string]$c, [double[]]$n) {
        if (-not $c) { return }
        $abs = $c -cmatch '[A-Z]'
        $i = 0
        while ($true) {
            switch ($c) {
                'M' {
                    if ($i + 1 -ge $n.Count) { return }
                    $xr.Value = $n[$i]; $yr.Value = $n[$i + 1]; $i += 2
                    [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value)
                    $c = 'L'
                }
                'm' {
                    if ($i + 1 -ge $n.Count) { return }
                    $xr.Value += $n[$i]; $yr.Value += $n[$i + 1]; $i += 2
                    [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value)
                    $c = 'l'
                }
                'L' {
                    if ($i + 1 -ge $n.Count) { return }
                    if ($abs) { $xr.Value = $n[$i]; $yr.Value = $n[$i + 1] } else { $xr.Value += $n[$i]; $yr.Value += $n[$i + 1] }
                    $i += 2
                    [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value)
                }
                'H' { if ($i -ge $n.Count) { return }; if ($abs) { $xr.Value = $n[$i] } else { $xr.Value += $n[$i] }; $i += 1; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'V' { if ($i -ge $n.Count) { return }; if ($abs) { $yr.Value = $n[$i] } else { $yr.Value += $n[$i] }; $i += 1; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'C' { if ($i + 5 -ge $n.Count) { return }; if ($abs) { $xr.Value = $n[$i + 4]; $yr.Value = $n[$i + 5] } else { $xr.Value += $n[$i + 4]; $yr.Value += $n[$i + 5] }; $i += 6; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'S' { if ($i + 3 -ge $n.Count) { return }; if ($abs) { $xr.Value = $n[$i + 2]; $yr.Value = $n[$i + 3] } else { $xr.Value += $n[$i + 2]; $yr.Value += $n[$i + 3] }; $i += 4; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'Q' { if ($i + 3 -ge $n.Count) { return }; if ($abs) { $xr.Value = $n[$i + 2]; $yr.Value = $n[$i + 3] } else { $xr.Value += $n[$i + 2]; $yr.Value += $n[$i + 3] }; $i += 4; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'T' { if ($i + 1 -ge $n.Count) { return }; if ($abs) { $xr.Value = $n[$i]; $yr.Value = $n[$i + 1] } else { $xr.Value += $n[$i]; $yr.Value += $n[$i + 1] }; $i += 2; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'A' { if ($i + 6 -ge $n.Count) { return }; if ($abs) { $xr.Value = $n[$i + 5]; $yr.Value = $n[$i + 6] } else { $xr.Value += $n[$i + 5]; $yr.Value += $n[$i + 6] }; $i += 7; [void]$pts.Add($xr.Value); [void]$pts.Add($yr.Value) }
                'Z' { return }
                default { return }
            }
        }
    }

    foreach ($t in $tokens) {
        $v = $t.Value
        if ($v.Length -eq 1 -and $v -match '[A-Za-z]') {
            if ($cmd) { Emit $pts ([ref]$x) ([ref]$y) $cmd $nums.ToArray() }
            $cmd = $v
            $nums.Clear()
        } else {
            [void]$nums.Add([double]$v)
        }
    }
    if ($cmd) { Emit $pts ([ref]$x) ([ref]$y) $cmd $nums.ToArray() }
    return ,$pts
}

function Poly-Area($pts) {
    $a = 0.0
    for ($i = 0; $i -lt $pts.Count - 2; $i += 2) {
        $a += $pts[$i] * $pts[$i + 3] - $pts[$i + 2] * $pts[$i + 1]
    }
    return $a / 2.0
}

function BBox($pts) {
    $xs = @(); $ys = @()
    for ($i = 0; $i -lt $pts.Count - 1; $i += 2) { $xs += $pts[$i]; $ys += $pts[$i + 1] }
    return @(
        ($xs | Measure-Object -Minimum).Minimum, ($ys | Measure-Object -Minimum).Minimum,
        ($xs | Measure-Object -Maximum).Maximum, ($ys | Measure-Object -Maximum).Maximum
    )
}

Write-Host "`n=== 7. Геометрия иконок (центровка, размер, вложенные контуры) ==="
Get-ChildItem $res\drawable -Filter ic_*.xml | Where-Object Name -notmatch 'launcher' | ForEach-Object {
    $file = $_.Name
    $xml = [xml](Get-Content -Raw $_.FullName)
    foreach ($p in $xml.SelectNodes('//*[local-name()="path"]')) {
        $d = $p.GetAttribute('pathData', $androidNs); if (-not $d) { continue }
        $idx = [System.Collections.Generic.List[int]]::new()
        for ($i = 0; $i -lt $d.Length; $i++) { if ($d[$i] -eq 'M' -or $d[$i] -eq 'm') { $idx.Add($i) } }
        if ($idx.Count -eq 0) { continue }
        $subs = @()
        for ($j = 0; $j -lt $idx.Count; $j++) {
            $start = $idx[$j]
            $len = if ($j + 1 -lt $idx.Count) { $idx[$j + 1] - $start } else { $d.Length - $start }
            $subs += $d.Substring($start, $len)
        }
        $boxes = @(); $signs = ''
        foreach ($s in $subs) {
            $pts = Trace-Sub $s
            if ($pts.Count -ge 6) {
                $a = Poly-Area $pts
                $signs += $(if ($a -gt 0) { 'p' } else { 'n' })
                $boxes += ,(BBox $pts)
            }
        }
        if ($boxes.Count -eq 0) { continue }
        $minx = ($boxes | ForEach-Object { $_[0] } | Measure-Object -Minimum).Minimum
        $miny = ($boxes | ForEach-Object { $_[1] } | Measure-Object -Minimum).Minimum
        $maxx = ($boxes | ForEach-Object { $_[2] } | Measure-Object -Maximum).Maximum
        $maxy = ($boxes | ForEach-Object { $_[3] } | Measure-Object -Maximum).Maximum
        $cx = ($minx + $maxx) / 2; $cy = ($miny + $maxy) / 2
        $w = $maxx - $minx; $h = $maxy - $miny
        $issues = @()
        if ([math]::Abs($cx - 12) -gt 1.2 -or [math]::Abs($cy - 12) -gt 1.2) { $issues += "центр ($([math]::Round($cx,1)),$([math]::Round($cy,1)))" }
        if ($subs.Count -eq 1 -and ($w -lt 15 -or $h -lt 15)) { $issues += "вся иконка мелкая ${w}x${h}" }
        if ($subs.Count -gt 1) {
            $uniq = ($signs.ToCharArray() | Sort-Object -Unique) -join ''
            if ($uniq.Length -eq 1) {
                # один знак опасен только при вложенности: отдельные фигуры так и рисуются
                $nested = $false
                for ($a = 0; $a -lt $boxes.Count; $a++) {
                    for ($b = 0; $b -lt $boxes.Count; $b++) {
                        if ($a -eq $b) { continue }
                        if ($boxes[$a][0] -ge $boxes[$b][0] -and $boxes[$a][1] -ge $boxes[$b][1] -and
                            $boxes[$a][2] -le $boxes[$b][2] -and $boxes[$a][3] -le $boxes[$b][3]) { $nested = $true }
                    }
                }
                if ($nested) { $issues += "$($subs.Count) контуров, все '$uniq', вложены — внутренние могут слиться" }
            }
        }
        if ($issues.Count) { "$file : $($issues -join '; ') [контуры:$signs]" }
    }
}

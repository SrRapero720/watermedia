#Requires -Version 7
# WRITES THE GITHUB WIKI FROM docs/DOCS-<LANG>.md: LANDING PAGE, SIDEBARS AND ONE PAGE PER NUMBERED SECTION OF EACH LANGUAGE
# .github/workflows/wiki.yml PUBLISHES THE RESULT. IT FAILS ON A LINK THAT LEADS NOWHERE, SO A BROKEN WIKI IS NEVER PUBLISHED
# USAGE: pwsh scripts/BuildWiki.ps1 -Out <empty folder>
param(
    [Parameter(Mandatory)][string]$Out,
    [string]$Docs = (Join-Path $PSScriptRoot '../docs')
)
$ErrorActionPreference = 'Stop'
$Out = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)

# WHAT THE DOCS DO NOT SAY. A NEW TRANSLATION NEEDS ITS ROW HERE
$languages = @(
    @{ Code = 'EN-US'; Folder = 'en-US'; Flag = '🇺🇸'; Name = 'English'; Pick = 'Choose your language'; All = 'Languages'; Home = 'Home' }
    @{ Code = 'ES-MX'; Folder = 'es-MX'; Flag = '🇲🇽'; Name = 'Español (México)'; Pick = 'Elige tu idioma'; All = 'Idiomas'; Home = 'Inicio' }
    @{ Code = 'ES-AR'; Folder = 'es-AR'; Flag = '🇦🇷'; Name = 'Español (Argentina)'; Pick = 'Elegí tu idioma'; All = 'Idiomas'; Home = 'Inicio' }
    @{ Code = 'PT-BR'; Folder = 'pt-BR'; Flag = '🇧🇷'; Name = 'Português (Brasil)'; Pick = 'Escolha seu idioma'; All = 'Idiomas'; Home = 'Início' }
    @{ Code = 'RU-RU'; Folder = 'ru-RU'; Flag = '🇷🇺'; Name = 'Русский'; Pick = 'Выберите язык'; All = 'Языки'; Home = 'Главная' }
    @{ Code = 'ZH-CN'; Folder = 'zh-CN'; Flag = '🇨🇳'; Name = '简体中文'; Pick = '选择你的语言'; All = '语言'; Home = '首页' }
)
# WORDS THE SIDEBARS KEEP AS WRITTEN HERE, SINCE THE DOC HEADINGS ARE ALL CAPS
$names = 'Minecraft', 'Binaries', 'FFmpeg', 'HTTPS', 'AI', 'IA', 'ИИ'
$banner = 'https://raw.githubusercontent.com/SrRapero720/watermedia/master/src/main/resources/assets/watermedia/textures/banner.png'

# GITHUB ANCHOR: LOWERCASE, KEEP LETTERS/DIGITS/MARKS/SPACE/HYPHEN/UNDERSCORE, SPACES BECOME HYPHENS
function Get-Anchor([string]$heading) {
    [regex]::Replace($heading.Trim().ToLowerInvariant(), '[^\p{L}\p{N}\p{M} _-]', '').Replace(' ', '-')
}

# '0.1 BINARIES AND FFMPEG' -> '0.1 Binaries and FFmpeg'
function Get-Label([string]$heading) {
    $number, $text = [regex]::Match($heading, '^(\d[\d.]* )?(.+)$').Groups[1, 2].Value
    $text = $text.ToLowerInvariant()
    foreach ($name in $names) { $text = [regex]::Replace($text, "\b$name\b", $name, 'IgnoreCase') }
    $number + $text.Substring(0, 1).ToUpperInvariant() + $text.Substring(1)
}

function Save-Page([string]$path, [string[]]$lines) {
    $file = Join-Path $Out $path
    [IO.Directory]::CreateDirectory((Split-Path $file)) | Out-Null
    [IO.File]::WriteAllText($file, ($lines -join "`n").TrimEnd() + "`n")
}

# CUTS A DOC AT ITS NUMBERED # HEADINGS: THE FIRST PAGE IS ALL THE TEXT BEFORE '# 0.'. SAMPLES INSIDE CODE FENCES ARE NO HEADINGS
function Read-Pages([string]$code) {
    $pages = [Collections.Generic.List[object]]::new()
    $pages.Add(@{ Heading = $null; Lines = [Collections.Generic.List[object]]::new(); Sections = @(); Anchors = @() })
    $fenced = $false
    foreach ($line in [IO.File]::ReadAllText((Join-Path $Docs "DOCS-$code.md")).Replace("`r`n", "`n").Split("`n")) {
        $fence = $line -match '^\s*```'
        if ($fence) { $fenced = !$fenced }
        $prose = !$fence -and !$fenced
        if ($prose -and $line -match '^(#{1,6}) (.+)$') {
            $level, $heading = $Matches[1].Length, $Matches[2].Trim()
            if ($level -eq 1 -and $heading -match '^\d+\. ') { $pages.Add(@{ Heading = $heading; Lines = [Collections.Generic.List[object]]::new(); Sections = @(); Anchors = @() }) }
            if ($level -eq 2) { $pages[-1].Sections += $heading }
            $pages[-1].Anchors += Get-Anchor $heading
        }
        $pages[-1].Lines.Add(@{ Text = $line; Prose = $prose })
    }
    if ($fenced) { throw "DOCS-$code.md has a code block that never closes" }
    , $pages
}

if ((Test-Path $Out) -and (Get-ChildItem $Out -Force)) { throw "The output folder is not empty: $Out" }
$found = @(Get-ChildItem $Docs -Filter 'DOCS-*.md' | ForEach-Object { $_.BaseName.Substring(5) })
$missing = @(Compare-Object $found $languages.Code | ForEach-Object InputObject)
if ($missing) { throw "docs/ and the language table of BuildWiki.ps1 disagree on: $($missing -join ', ')" }

# THE ENGLISH HEADINGS NAME THE PAGES OF EVERY LANGUAGE: '1. STARTUP' -> '1-Startup'
$slugs = @('Home') + @(Read-Pages 'EN-US' | ForEach-Object { $_ } | Where-Object Heading | ForEach-Object {
    $number, $text = $_.Heading -split '\. ', 2
    "$number-" + $text.Substring(0, 1) + (Get-Anchor $text.Substring(1))
})

$problems = @()
foreach ($language in $languages) {
    $code = $language.Code
    $pages = Read-Pages $code
    if ($pages.Count -ne $slugs.Count) { throw "DOCS-$code.md has $($pages.Count - 1) numbered sections, the English one $($slugs.Count - 1)" }

    # A LINK INTO ANOTHER PAGE GETS ITS NAME. ONE WITHIN THE PAGE STAYS
    for ($i = 0; $i -lt $pages.Count; $i++) {
        $lines = foreach ($line in $pages[$i].Lines) {
            if (!$line.Prose) { $line.Text; continue }
            [regex]::Replace($line.Text, '\]\(([^)\s]+)\)', {
                param($link)
                $target = $link.Groups[1].Value
                if ($target -match '^(https?:|mailto:)') { return $link.Value }
                $anchor = $target.TrimStart('#')
                if ($target.StartsWith('#') -and $pages[$i].Anchors -ccontains $anchor) { return $link.Value }
                $owners = @(0..($pages.Count - 1) | Where-Object { $target.StartsWith('#') -and $pages[$_].Anchors -ccontains $anchor })
                if ($owners.Count -ne 1) { $script:problems += "DOCS-$code.md: $target matches $($owners.Count) headings"; return $link.Value }
                "]($code-$($slugs[$owners[0]])#$anchor)"
            })
        }
        Save-Page "$($language.Folder)/$code-$($slugs[$i]).md" $lines
    }

    Save-Page "$($language.Folder)/_Sidebar.md" @(
        "[🌐 $($language.All)](Home)", ''
        for ($i = 0; $i -lt $pages.Count; $i++) {
            $page = "$code-$($slugs[$i])"
            "- [$(if ($i) { Get-Label $pages[$i].Heading } else { $language.Home })]($page)"
            foreach ($section in $pages[$i].Sections) { "  - [$(Get-Label $section)]($page#$(Get-Anchor $section))" }
        }
    )
    "$code`: $($pages.Count) pages"
}
if ($problems) { throw "Broken links:`n$($problems -join "`n")" }

$picker = $languages | ForEach-Object { "- $($_.Flag) [$($_.Name)]($($_.Code)-Home)" }
Save-Page 'Home.md' (@("![WATERMeDIA banner]($banner)", '', '# 🦆 WATERMeDIA WIKI', '', ($languages.Pick -join ' · '), '') + $picker)
Save-Page '_Sidebar.md' (@('**🌐 [Home](Home)**', '') + $picker)

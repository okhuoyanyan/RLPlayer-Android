function Get-ProjectOutputPath {
    param(
        [Parameter(Mandatory)] [string] $Path,
        [Parameter(Mandatory)] [string] $Label
    )

    $projectRoot = [IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot)).TrimEnd('\')
    $pathText = $Path.Replace('/', '\')
    if ($pathText -match '^[A-Za-z]:\\(?!\\)') {
        $candidate = $pathText
    } elseif ($pathText -match '^\\|:') {
        throw "$Label must be a project-relative path or an absolute drive path."
    } else {
        $candidate = Join-Path $projectRoot $pathText
    }

    $fullPath = [IO.Path]::GetFullPath($candidate)
    $driveRoot = [IO.Path]::GetPathRoot($fullPath)
    if ($fullPath -eq $driveRoot) { throw "$Label must be inside a drive folder." }
    $components = $fullPath.Substring($driveRoot.Length).TrimEnd('\').Split('\')
    if ($components -match '[. ]$|[:*?"<>|]') { throw "$Label contains an invalid path component." }

    $fullPath = $fullPath.TrimEnd('\')
    if ($driveRoot -eq [IO.Path]::GetPathRoot($projectRoot) -and
        $fullPath -ne $projectRoot -and
        !$fullPath.StartsWith($projectRoot + '\', [StringComparison]::OrdinalIgnoreCase)) {
        throw "$Label must stay inside $projectRoot on the project drive."
    }

    $ancestor = $driveRoot
    foreach ($component in $components) {
        $ancestor = Join-Path $ancestor $component
        try {
            $item = Get-Item -LiteralPath $ancestor -Force -ErrorAction Stop
        } catch {
            if ($_.CategoryInfo.Category -eq 'ObjectNotFound') { break }
            throw
        }
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw "$Label uses a filesystem link: $ancestor"
        }
    }

    return $fullPath
}

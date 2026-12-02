$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\ProjectOutputPath.ps1"

try {
    $null = Get-ProjectOutputPath -Path $env:TEMP -Label 'Gradle temporary directory'
    $null = Get-ProjectOutputPath -Path $env:GRADLE_USER_HOME -Label 'GRADLE_USER_HOME'
    foreach ($buildPath in @('.gradle', 'build', 'app/build', 'app/.cxx', 'app/.externalNativeBuild')) {
        $null = Get-ProjectOutputPath -Path $buildPath -Label "Gradle $buildPath"
    }
    $property = '-D(?:gradle\.user\.home|java\.io\.tmpdir)'
    $assignment = '"(?<label>' + $property + ')=(?<path>[^"]+)"|' +
                  '(?<label>' + $property + ')=(?:"(?<path>[^"]+)"|(?<path>[^\s"]+))'
    foreach ($options in @($env:JAVA_OPTS, $env:GRADLE_OPTS, $env:JAVA_TOOL_OPTIONS,
                           $env:JDK_JAVA_OPTIONS, $env:_JAVA_OPTIONS)) {
        foreach ($match in [regex]::Matches([string]$options, $assignment)) {
            $null = Get-ProjectOutputPath -Path $match.Groups['path'].Value -Label $match.Groups['label'].Value
        }
    }
    $pathOptions = @('-g', '--gradle-user-home', '--project-cache-dir', '-p', '--project-dir')
    for ($index = 0; $index -lt $args.Count; $index++) {
        $option = $args[$index]
        if ($option -eq '--') { break }
        if ($option -in $pathOptions) {
            $index++
            if ($index -ge $args.Count) { throw "Gradle option $option requires a path." }
            $null = Get-ProjectOutputPath -Path $args[$index] -Label $option
        } elseif ($option -match '^(--gradle-user-home|--project-cache-dir|--project-dir|-Dgradle\.user\.home|-Djava\.io\.tmpdir)=(.+)$' -or
                  $option -match '^(-g|-p)=?(.+)$') {
            $null = Get-ProjectOutputPath -Path $Matches[2] -Label $Matches[1]
        }
    }
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}

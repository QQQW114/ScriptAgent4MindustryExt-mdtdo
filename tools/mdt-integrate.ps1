$python = if ($IsLinux -or $IsMacOS) { "python3" } else { "python" }
& $python -X utf8 (Join-Path $PSScriptRoot "mdt-integrate.py") @args
exit $LASTEXITCODE

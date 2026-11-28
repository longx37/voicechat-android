"""Install only the Android command-line tools, inside this project's tools/."""
from pathlib import Path
import shutil
import subprocess
import zipfile

root=Path(__file__).resolve().parent
sdk=root/'android-sdk'
latest=sdk/'cmdline-tools/latest'
if not (latest/'bin/sdkmanager.bat').is_file():
    url='https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip'
    download=root/'downloads'/url.rsplit('/',1)[1]
    download.parent.mkdir(parents=True,exist_ok=True)
    if not download.exists() or not zipfile.is_zipfile(download):
        print('Downloading official Android command-line tools',flush=True)
        subprocess.run(['curl.exe','--ssl-revoke-best-effort','--fail','--location',
                        '--connect-timeout','15','--max-time','240','--output',str(download),url],check=True)
    extracted=root/'downloads/cmdline-extracted'
    with zipfile.ZipFile(download) as archive:
        archive.extractall(extracted)
    latest.parent.mkdir(parents=True,exist_ok=True)
    shutil.move(str(extracted/'cmdline-tools'),str(latest))
print(latest/'bin/sdkmanager.bat',flush=True)

"""Generate Android notices from releaseRuntimeClasspath, not the build plugins."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.request import urlopen
from xml.etree import ElementTree
from zipfile import ZipFile
import sys

root = Path(__file__).resolve().parents[1]
out = root / 'android-dwg/app/src/main/assets/licenses'
lab = '--lab' in sys.argv
inputs = 'license-inputs-lab.txt' if lab else 'license-inputs.txt'
cache = root / '.local/license-poms'
cache.mkdir(exist_ok=True)
artifacts = {}
for line in (root / '.local' / inputs).read_text(encoding='utf-8-sig').splitlines():
    coordinate, path = line.split('|')
    if artifacts.setdefault(coordinate, Path(path)) != Path(path):
        raise ValueError('Multiple artifacts for ' + coordinate)


def read_license(group, name, version, repo, depth=0):
    if depth > 5:
        raise ValueError('Unresolved parent')
    filename = f'{name}-{version}.pom'
    relative = f'{group.replace(".", "/")}/{name}/{version}/{filename}'
    pom = next((repo / group / name / version).glob('*/' + filename), cache / relative)
    if not pom.exists():
        base = ('https://dl.google.com/dl/android/maven2/' if group.startswith('androidx.')
                else 'https://repo.maven.apache.org/maven2/')
        with urlopen(base + relative, timeout=15) as response:
            data = response.read()
        ElementTree.fromstring(data)
        pom.parent.mkdir(parents=True, exist_ok=True)
        pom.write_bytes(data)
    licenses = ElementTree.parse(pom).findall('./{*}licenses/{*}license')
    if not licenses:
        parent = ElementTree.parse(pom).find('./{*}parent')
        if parent is None:
            raise ValueError(pom.name)
        parts = [parent.findtext('{*}' + key) for key in ('groupId', 'artifactId', 'version')]
        return read_license(*parts, repo, depth + 1)
    return licenses, pom


def inspect(coordinate):
    licenses, pom = read_license(*coordinate.split(':'), artifacts[coordinate].parents[4])
    names = [item.findtext('{*}name', '') for item in licenses]
    if coordinate == 'org.checkerframework:checker-qual:3.43.0' and names == ['The MIT License']:
        return coordinate + ' (MIT, see below)'
    if coordinate.startswith('androidx.camera:camera-core:'):
        if 'libyuv' not in pom.read_text() or not (out / 'libyuv-BSD.txt').exists():
            raise ValueError('Check CameraX libyuv notice')
        names.remove('BSD-3-Clause' if 'BSD-3-Clause' in names else 'BSD License')
        extra = ' + libyuv-BSD.txt'
    else:
        extra = ''
    if len(names) != 1 or 'apache' not in names[0].lower() or '2' not in names[0]:
        raise ValueError((coordinate, names))
    return coordinate + extra


with ThreadPoolExecutor(max_workers=6) as pool:
    records = list(pool.map(inspect, sorted(artifacts)))
with ZipFile(artifacts[next(k for k in artifacts if k.startswith('androidx.activity:activity-compose:'))]) as archive:
    apache = archive.read('META-INF/androidx/activity/activity-compose/LICENSE.txt').decode()
outputs = {'Android-Apache-2.0.txt': apache,
           'Android-runtime.txt': 'Apache-2.0 (see Android-Apache-2.0.txt). Additional notices as marked.\n\n'
           + '\n'.join(records) + '\n'}
for coordinate, artifact in artifacts.items():
    if coordinate == 'org.checkerframework:checker-qual:3.43.0':
        with ZipFile(artifact) as archive:
            notice = archive.read('META-INF/LICENSE.txt').decode('utf-8')
        if 'Copyright' not in notice or 'MIT License:' not in notice:
            raise ValueError('Missing Checker Framework notice')
        outputs['Android-runtime.txt'] += '\n' + notice
for name, value in outputs.items():
    shared = lab and name != 'Android-runtime.txt'
    destination = root / 'android-dwg/app/src/lab/assets/licenses' if lab and not shared else out
    if '--check' in sys.argv or shared:
        if (destination / name).read_text(encoding='utf-8') != value:
            raise SystemExit('Stale notice: ' + name)
    else:
        destination.mkdir(parents=True, exist_ok=True)
        (destination / name).write_text(value, encoding='utf-8', newline='\n')
print(len(records), 'Android runtime modules')

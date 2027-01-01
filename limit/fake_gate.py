import json, os, pathlib, sys
here = pathlib.Path(__file__).parent
with open(here / 'children.log', 'a') as log:
    log.write(json.dumps({'argv': sys.argv, 'env': dict(os.environ)}) + '\n')
n = int((here / 'gate').read_text()) if (here / 'gate').exists() else 99
(here / 'gate').write_text(str(n - 1))
sys.exit(0 if n > 0 else 1)

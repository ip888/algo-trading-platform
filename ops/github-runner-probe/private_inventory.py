"""Bounded read-only inventory; publish only ciphertext for this operator's key."""
import json
import os
from pathlib import Path
import subprocess
import probe

def main():
    token, machines = None, None
    for name in probe.TOKEN_NAMES:
        candidate = os.environ.get(name, '').strip()
        if not candidate:
            continue
        code, body = probe.http(probe.MACHINES, candidate)
        if code == 200 and isinstance(body, list):
            token, machines = candidate, body
            break
    if machines is None:
        raise RuntimeError('Protected Fly access unavailable')
    active = [m for m in machines if m.get('state') not in ('destroyed','destroying')]
    if len(active) != 1 or active[0].get('state') != 'started':
        raise RuntimeError('Expected one started Machine')
    machine = active[0]
    result = {"machine": {key:machine.get(key) for key in
        ("id","name","state","region","created_at","updated_at","image_ref")},
        "config": {key:machine.get("config",{}).get(key) for key in
        ("restart","mounts","metadata","guest")}}
    source = Path(__file__).with_name("production_snapshot.py").read_text()
    code, execution = probe.http(probe.MACHINES+'/'+machine['id']+'/exec',token,
        {'cmd':'python3 -','stdin':source,'timeout':60})
    if code != 200 or not isinstance(execution,dict) or execution.get('exit_code',0) or execution.get('exit_signal',0):
        raise RuntimeError('Inventory did not complete')
    result['production'] = json.loads(execution.get('stdout',''))
    if result['production'].get('completed') is not True:
        raise RuntimeError('Inventory completion marker missing')
    encryption = subprocess.run(["node",str(Path(__file__).with_name("encrypt_inventory.cjs"))],
        input=json.dumps(result).encode(), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if encryption.returncode:
        raise RuntimeError("Inventory encryption failed")
    output = encryption.stdout.decode()
    if not output.startswith("ENCRYPTED_INVENTORY="):
        raise RuntimeError("Encrypted output marker missing")
    print(output,end="")

if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(json.dumps({"inventory_failed":True,"error_type":type(error).__name__}))
        raise SystemExit(1)

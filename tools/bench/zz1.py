import pathlib
import base64

p = pathlib.Path("tools/bench/device_trace_smoke.py").read_bytes().splitlines()


def dump(a, b):
    for i in range(a, b+1):
        print(i, base64.b64encode(p[i-1]).decode())


dump(590, 670)
print("---SEP590-670-DONE---")
dump(1475, 1570)
print("---SEP1475-1570-DONE---")

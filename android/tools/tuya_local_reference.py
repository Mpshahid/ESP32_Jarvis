"""
Reference implementation of Tuya's local (LAN) protocol, versions 3.4 and 3.5, used to check the Android
port (TuyaLocal.kt) against the real devices before it ships. Not tinytuya: written from the protocol so
every byte is known.

    python tuya_local_reference.py discover            # listen for device announcements (UDP 6667 / 7000)
    python tuya_local_reference.py status <name>       # read a device's real state
    python tuya_local_reference.py set <name> <dp> <json-value>

Keys and ids come from the Tuya cloud with tools/secrets/tinytuya.json; nothing is printed except states.
"""
import base64, hashlib, hmac, json, os, socket, struct, sys, time
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

UDP_KEY = hashlib.md5(b"yGAdlopoPVldABfn").digest()
P55, S55, P66, S66 = 0x000055AA, 0x0000AA55, 0x00006699, 0x00009966
NEG_START, NEG_RESP, NEG_FINISH, CONTROL_NEW, STATUS, HEARTBEAT, QUERY_NEW = 3, 4, 5, 13, 8, 9, 16
NO_HEADER = {QUERY_NEW, HEARTBEAT, NEG_START, NEG_RESP, NEG_FINISH, 18}


def ecb(key, data, enc):
    c = Cipher(algorithms.AES(key), modes.ECB()).encryptor() if enc else Cipher(algorithms.AES(key), modes.ECB()).decryptor()
    return c.update(data) + c.finalize()


def pad(b): n = 16 - len(b) % 16; return b + bytes([n]) * n
def unpad(b): return b[:-b[-1]] if b and 1 <= b[-1] <= 16 else b


# ---------------------------------------------------------------- framing
def pack(version, key, seq, cmd, payload):
    if version >= 3.5:
        iv = os.urandom(12)
        header = struct.pack(">IHIII", P66, 0, seq, cmd, len(payload) + 28)
        ct = AESGCM(key).encrypt(iv, payload, header[4:])          # ciphertext + tag
        return header + iv + ct + struct.pack(">I", S66)
    enc = ecb(key, pad(payload), True)
    header = struct.pack(">IIII", P55, seq, cmd, len(enc) + 36)
    mac = hmac.new(key, header + enc, hashlib.sha256).digest()
    return header + enc + mac + struct.pack(">I", S55)


def unpack(version, key, data):
    """-> (cmd, payload bytes, rest) or None if incomplete."""
    if len(data) < 4: return None
    prefix = struct.unpack(">I", data[:4])[0]
    if prefix == P66:
        if len(data) < 18: return None
        _, _, seq, cmd, ln = struct.unpack(">IHIII", data[:18])
        end = 18 + ln + 4
        if len(data) < end: return None
        iv, body = data[18:30], data[30:18 + ln]
        plain = AESGCM(key).decrypt(iv, body, data[4:18])
        if len(plain) >= 4 and plain[:3] == b"\0\0\0" and (len(plain) == 4 or plain[4:5] in (b"{", b"3") or cmd in (NEG_RESP,)):
            plain = plain[4:]                                       # return code
        return cmd, plain, data[end:]
    if prefix == P55:
        _, seq, cmd, ln = struct.unpack(">IIII", data[:16])
        end = 16 + ln
        if len(data) < end: return None
        body = data[16:end - 36]
        if len(body) % 16 == 4: body = body[4:]                     # return code from the device
        plain = unpad(ecb(key, body, False)) if body else b""
        return cmd, plain, data[end:]
    raise ValueError("bad prefix %08x" % prefix)


def strip_header(p):
    return p[15:] if p[:2] == b"3." and len(p) >= 15 else p


# ---------------------------------------------------------------- session
class Local:
    def __init__(self, ip, key, version):
        self.ip, self.real, self.version, self.seq = ip, key.encode(), version, 1
        self.s = socket.create_connection((ip, 6668), timeout=5)
        self.buf = b""
        self.key = self._negotiate()

    def send(self, cmd, payload, key=None):
        self.s.sendall(pack(self.version, key or self.key, self.seq, cmd, payload)); self.seq += 1

    def recv(self, key=None, want=None, timeout=5):
        self.s.settimeout(timeout); end = time.time() + timeout
        while time.time() < end:
            got = unpack(self.version, key or self.key, self.buf)
            if got:
                cmd, payload, self.buf = got
                if want is None or cmd in want: return cmd, payload
                continue
            self.buf += self.s.recv(4096)
        raise TimeoutError

    def _negotiate(self):
        local_nonce = b"0123456789abcdef"
        self.send(NEG_START, local_nonce, key=self.real)
        cmd, p = self.recv(key=self.real, want={NEG_RESP})
        remote_nonce, mac = p[-48:-32], p[-32:]
        assert mac == hmac.new(self.real, local_nonce, hashlib.sha256).digest(), "nonce check failed"
        self.send(NEG_FINISH, hmac.new(self.real, remote_nonce, hashlib.sha256).digest(), key=self.real)
        x = bytes(a ^ b for a, b in zip(local_nonce, remote_nonce))
        if self.version >= 3.5:
            return AESGCM(self.real).encrypt(local_nonce[:12], x, None)[:16]
        return ecb(self.real, x, True)

    def status(self):
        self.send(QUERY_NEW, b"{}")
        while True:
            cmd, p = self.recv(want={QUERY_NEW, STATUS})
            p = strip_header(p)
            if p.startswith(b"{"):
                j = json.loads(p); return j.get("dps") or j.get("data", {}).get("dps")

    def set(self, dps):
        body = json.dumps({"protocol": 5, "t": int(time.time()), "data": {"dps": dps}}, separators=(",", ":")).encode()
        self.send(CONTROL_NEW, (b"%.1f" % self.version) + b"\0" * 12 + body)
        end = time.time() + 4
        while time.time() < end:
            cmd, p = self.recv(want={STATUS, CONTROL_NEW}, timeout=end - time.time())
            p = strip_header(p)
            if cmd == STATUS and p.startswith(b"{"): return json.loads(p)
        return None


# ---------------------------------------------------------------- discovery
def discover(seconds=8):
    found = {}
    socks = []
    for port in (6666, 6667, 7000):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("", port)); s.settimeout(0.3); socks.append(s)
    # 3.5 devices answer a broadcast request instead of announcing themselves
    me = socket.gethostbyname(socket.gethostname())
    try:
        t = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); t.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        t.connect((os.environ.get("TUYA_LAN_PEER", "192.168.1.1"), 80)); me = t.getsockname()[0]; t.close()   # the home Wi-Fi interface
    except Exception: pass
    req = pack(3.5, UDP_KEY, 0, 0x25, json.dumps({"from": "app", "ip": me}).encode())
    b = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); b.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1); b.bind((me, 0))
    bcast = me.rsplit(".", 1)[0] + ".255"
    end = time.time() + seconds; last = 0
    while time.time() < end:
        if time.time() - last > 2: b.sendto(req, (bcast, 7000)); last = time.time()
        for s in socks:
            try: data, (ip, _) = s.recvfrom(4096)
            except socket.timeout: continue
            try:
                prefix = struct.unpack(">I", data[:4])[0]
                if prefix == P66:
                    _, _, seq, cmd, ln = struct.unpack(">IHIII", data[:18])
                    plain = AESGCM(UDP_KEY).decrypt(data[18:30], data[30:18 + ln], data[4:18])
                    plain = plain[4:] if plain[:1] == b"\0" else plain
                else:
                    body = data[20:-8]
                    plain = unpad(ecb(UDP_KEY, body, False)) if s.getsockname()[1] == 6667 else body
                j = json.loads(plain.rstrip(bytes(1)).decode("utf-8", "replace"))
                if "gwId" not in j: continue                               # our own request, or another app's
                found[j["gwId"]] = (ip, j.get("version"))
            except Exception as e:
                if os.environ.get("DEBUG"): print("udp", s.getsockname()[1], ip, type(e).__name__, e, data[:24].hex())
    return found


if __name__ == "__main__":
    import tinytuya
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    c = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "secrets", "tinytuya.json")))
    cloud = tinytuya.Cloud(apiRegion=c["apiRegion"], apiKey=c["apiKey"], apiSecret=c["apiSecret"])
    devs = {d["name"].strip(): d for d in cloud.cloudrequest("/v1.0/iot-01/associated-users/devices?size=50")["result"]["devices"]}
    found = discover()
    if sys.argv[1] == "discover":
        byid = {d["id"]: n for n, d in devs.items()}
        for i, (ip, v) in found.items(): print(f"{byid.get(i, i):30s} {ip:15s} v{v}")
    else:
        d = devs[sys.argv[2]]
        ip, v = found[d["id"]]
        dev = Local(ip, d["local_key"], float(v))
        print("session ok, v%s" % v)
        if sys.argv[1] == "status": print("dps:", dev.status())
        else: print("result:", dev.set({sys.argv[3]: json.loads(sys.argv[4])}))

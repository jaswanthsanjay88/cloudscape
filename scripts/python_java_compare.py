import json
import math

C = 4
G = 320
BASE = 192
NY = 60
SEED = 1234


def i32(v):
    return v & 0xFFFFFFFF


def h01(i, j, k):
    x = i32(i * 374761393 + j * 668265263 + k * 1274126177 + SEED * 1103515245)
    x = i32((x ^ (x >> 13)) * 1274126177)
    return ((x ^ (x >> 16)) & 0xFFFFFF) / float(1 << 24)


def rnoise(a, b, c):
    n = i32(a * 374761393 + b * 668265263 + c * 1442695041 + SEED)
    n = i32((n ^ (n >> 13)) * 1274126177)
    return ((n ^ (n >> 16)) & 0xFFFF) / 65535.0


def vnoise(x, y, z):
    xi = math.floor(x)
    yi = math.floor(y)
    zi = math.floor(z)
    fx = x - xi
    fy = y - yi
    fz = z - zi
    u = fx * fx * (3.0 - 2.0 * fx)
    v = fy * fy * (3.0 - 2.0 * fy)
    w = fz * fz * (3.0 - 2.0 * fz)

    def L(a, b, t):
        return a + (b - a) * t

    return L(
        L(
            L(rnoise(xi, yi, zi), rnoise(xi + 1, yi, zi), u),
            L(rnoise(xi, yi + 1, zi), rnoise(xi + 1, yi + 1, zi), u),
            v,
        ),
        L(
            L(rnoise(xi, yi, zi + 1), rnoise(xi + 1, yi, zi + 1), u),
            L(rnoise(xi, yi + 1, zi + 1), rnoise(xi + 1, yi + 1, zi + 1), u),
            v,
        ),
        w,
    )


def fbm(x, y, z):
    return (vnoise(x / 32.0, y / 32.0, z / 32.0) + 0.5 * vnoise(x / 16.0, y / 16.0, z / 16.0) + 0.25 * vnoise(x / 8.0, y / 8.0, z / 8.0)) / 1.75


def cluster(i, j):
    if h01(i, j, 0) >= 0.85:
        return None
    cx = (i + 0.5 + 0.6 * (h01(i, j, 1) - 0.5)) * G
    cz = (j + 0.5 + 0.6 * (h01(i, j, 2) - 0.5)) * G
    s = 0.65 + 0.75 * (h01(i, j, 3) ** 2)
    R, H = 138.0 * s, 140.0 * s
    E = []
    n = [10]

    def u():
        n[0] += 1
        return h01(i, j, n[0])

    big = []
    for k in range(5):
        t = 2.0 * math.pi * (k + u() * 0.5) / 5.0
        d = 0.55 * R * math.sqrt(u())
        a = R * (0.40 + 0.15 * u())
        big.append((cx + d * math.cos(t), BASE + 0.12 * H, cz + d * math.sin(t), a, 0.38 * H))
    for k in range(5):
        t = 2.0 * math.pi * u()
        d = 0.45 * R * u()
        a = R * (0.24 + 0.16 * u())
        y = BASE + H * (0.35 + 0.40 * u()) * (1.0 - 0.3 * d / R)
        big.append((cx + d * math.cos(t), y, cz + d * math.sin(t), a, min(0.85 * a, 0.45 * H)))
    E.extend(big)
    for (x, y, z, a, b) in big:
        for _ in range(9):
            dy = u()
            t = 2.0 * math.pi * u()
            q = math.sqrt(1.0 - dy * dy)
            r = a * (0.22 + 0.14 * u())
            E.append((x + 0.92 * a * q * math.cos(t), y + 0.92 * b * dy, z + 0.92 * a * q * math.sin(t), r, r * 0.85))
    return E, H


def is_filled(wx, wy, wz):
    if wy < BASE or wy >= BASE + NY * C:
        return False
    gx0 = math.floor((wx - 530.0) / G)
    gx1 = math.floor((wx + 530.0) / G)
    gz0 = math.floor((wz - 530.0) / G)
    gz1 = math.floor((wz + 530.0) / G)
    min_d = 9.0
    for j in range(gz0, gz1 + 1):
        for i in range(gx0, gx1 + 1):
            c = cluster(i, j)
            if not c:
                continue
            for (ex, ey, ez, a, b) in c[0]:
                dx = (wx - ex) / a
                dy = (wy - ey) / b
                dz = (wz - ez) / a
                d = math.sqrt(dx * dx + dy * dy + dz * dz)
                if d < min_d:
                    min_d = d
    if min_d >= 1.4:
        return False
    w = fbm(wx, wy, wz)
    lift = 14.0 * vnoise(wx / 40.0, 0.0, wz / 40.0)
    return (min_d < 1.0 + 0.8 * (w - 0.5)) and ((wy - BASE) >= lift)


POINTS = [
    (162.0, 210.0, 162.0),
    (162.0, 250.0, 162.0),
    (162.0, 290.0, 162.0),
    (162.0, 194.0, 162.0),
    (118.0, 226.0, 198.0),
    (210.0, 238.0, 114.0),
    (-142.0, 222.0, 162.0),
    (-142.0, 266.0, 162.0),
    (-142.0, 310.0, 162.0),
    (-462.0, 234.0, -158.0),
    (-462.0, 274.0, -158.0),
    (-2.0, 222.0, 2.0),
    (2.0, 222.0, 2.0),
    (498.0, 238.0, 498.0),
    (498.0, 294.0, 498.0),
    (-126.0, 194.0, 126.0),
    (126.0, 218.0, 126.0),
    (318.0, 242.0, -162.0),
    (322.0, 242.0, -162.0),
    (802.0, 230.0, -478.0),
]

if __name__ == "__main__":
    results = [{"wx": wx, "wy": wy, "wz": wz, "filled": is_filled(wx, wy, wz)} for (wx, wy, wz) in POINTS]
    print(json.dumps(results, indent=2))

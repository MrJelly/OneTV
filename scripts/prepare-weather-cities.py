import csv
import gzip
import math
import re
import struct
import sys
from pathlib import Path

TW_CENTERS = {
    "7101": (121.51, 25.04), "7102": (120.30, 22.63), "7103": (120.23, 23.00), "7104": (120.67, 24.15),
    "7105": (118.32, 24.44), "7106": (120.69, 23.91), "7107": (121.74, 25.13), "7108": (120.97, 24.81),
    "7109": (120.45, 23.48), "7111": (121.47, 25.01), "7112": (121.76, 24.73), "7113": (121.01, 24.84),
    "7114": (121.30, 24.99), "7115": (120.82, 24.56), "7117": (120.54, 24.08), "7119": (120.26, 23.46),
    "7121": (120.54, 23.71), "7124": (120.49, 22.67), "7125": (121.15, 22.76), "7126": (121.60, 23.99),
    "7127": (119.58, 23.57), "7128": (119.95, 26.16),
}
DIRECT_MUNICIPAL = {"11", "12", "31", "50", "81", "82"}
SKIP_IDS = {"1101", "1201", "3101", "5001", "5002", "8100", "810000", "8200", "820000"}
PARENT_REMAP = {"1101": "11", "1201": "12", "3101": "31", "5001": "50", "5002": "50", "8100": "81", "8200": "82"}
GEO_LINE = re.compile(r'^(\d+),(\d+),(\d+),"([^"]*)","([^"]*)","([^"]*)"')


def gcj_to_wgs(lng: float, lat: float) -> tuple[float, float]:
    if not (72.004 <= lng <= 137.8347 and 0.8293 <= lat <= 55.8271):
        return lat, lng
    a, ee = 6378245.0, 0.00669342162296594323
    x, y = lng - 105.0, lat - 35.0
    d_lat = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * math.sqrt(abs(x))
    d_lat += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
    d_lat += (20.0 * math.sin(y * math.pi) + 40.0 * math.sin(y / 3.0 * math.pi)) * 2.0 / 3.0
    d_lat += (160.0 * math.sin(y / 12.0 * math.pi) + 320.0 * math.sin(y * math.pi / 30.0)) * 2.0 / 3.0
    d_lng = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * math.sqrt(abs(x))
    d_lng += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
    d_lng += (20.0 * math.sin(x * math.pi) + 40.0 * math.sin(x / 3.0 * math.pi)) * 2.0 / 3.0
    d_lng += (150.0 * math.sin(x / 12.0 * math.pi) + 300.0 * math.sin(x / 30.0 * math.pi)) * 2.0 / 3.0
    rad_lat = lat / 180.0 * math.pi
    magic = 1.0 - ee * math.sin(rad_lat) ** 2
    sqrt_magic = math.sqrt(magic)
    d_lat = (d_lat * 180.0) / ((a * (1.0 - ee)) / (magic * sqrt_magic) * math.pi)
    d_lng = (d_lng * 180.0) / (a / sqrt_magic * math.cos(rad_lat) * math.pi)
    return lat - d_lat, lng - d_lng


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit("Usage: prepare-weather-cities.py <ok_data_level3.csv> <ok_geo.csv>")
    geo_map: dict[str, str] = {}
    with open(sys.argv[2], encoding="utf-8-sig") as handle:
        next(handle, None)
        for line in handle:
            match = GEO_LINE.match(line)
            if match:
                geo_map[match.group(1)] = match.group(6)

    entries = []
    id_to_idx: dict[str, int] = {}
    with open(sys.argv[1], encoding="utf-8-sig", newline="") as handle:
        for row in csv.DictReader(handle):
            area_id = row["id"]
            if area_id.startswith("91") or area_id in SKIP_IDS:
                continue
            if area_id in TW_CENTERS:
                lon_wgs, lat_wgs = TW_CENTERS[area_id]
                lat, lon = lat_wgs, lon_wgs
            else:
                geo = geo_map.get(area_id, "")
                if not geo or geo == "EMPTY":
                    continue
                lng_s, lat_s = geo.split()
                if area_id.startswith("71"):
                    lat, lon = float(lat_s), float(lng_s)
                else:
                    lat, lon = gcj_to_wgs(float(lng_s), float(lat_s))

            eff_pid = PARENT_REMAP.get(row["pid"], row["pid"])
            parent_idx = id_to_idx.get(eff_pid, -1) if eff_pid != "0" else -1
            deep = 1 if area_id in DIRECT_MUNICIPAL else int(row["deep"])
            short_name = row["name"]
            ext_name = row["ext_name"]
            suffix = ext_name[len(short_name):] if ext_name.startswith(short_name) else "=" + ext_name
            id_to_idx[area_id] = len(entries)
            entries.append((parent_idx, deep, round(lat * 100), round(lon * 100), short_name, suffix, row["pinyin"].lower()))

    buf = bytearray(struct.pack(">H", len(entries)))
    for e in entries:
        buf.extend(struct.pack(">h", e[0]))
    for e in entries:
        buf.append(e[1])
    for e in entries:
        buf.extend(struct.pack(">h", e[2]))
    for e in entries:
        buf.extend(struct.pack(">h", e[3]))
    text_block = "\n".join(e[4] for e in entries) + "\0" + "\n".join(e[5] for e in entries) + "\0" + "\n".join(e[6] for e in entries)
    buf.extend(text_block.encode("utf-8"))

    target = Path(__file__).resolve().parents[1] / "app/src/main/assets/weather-cities.dat"
    target.write_bytes(gzip.compress(bytes(buf), compresslevel=9, mtime=0))


if __name__ == "__main__":
    main()

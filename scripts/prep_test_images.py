"""
端到端联调用的测试图片准备：
1) 生成 3 张不同图片 + 1 张"同图重压缩"副本（用来验证相似去重）
2) 每张产出：缩略图字节、SHA-256 前 32 位（精确去重）、64bit 感知哈希（相似去重）

⚠ 两条硬约束（都踩过）：
   1. 哈希必须算在"缩略图"上，不是原图 —— 服务端只存缩略图，输入分辨率不一致会差 20 位；
   2. 哈希算法必须与前端 src/utils/image.js 的 boxHash 逐位等价：
      整数盒平均搭 8×9 灰度网格 + 相邻列比较。不能用 PIL 的 resize 做这一步
      （LANCZOS 与浏览器双线性不同，同一张图差 20 位）；也不能改成与全局均值比较
      （偏亮图几乎全 1，两张不同图只差 3 位，会误判重复）。

注意：这是给 curl 联调和"没有真机相册"时用的脚手架，不进业务代码。
"""
import hashlib
import io
import os
import requests
from PIL import Image

OUT = os.path.dirname(os.path.abspath(__file__))
SEEDS = [("a", "precall-a"), ("b", "precall-b"), ("c", "precall-c")]


def box_dhash(img: Image.Image) -> str:
    """8×9 整数盒平均网格 + 相邻列比较 → 16 位十六进制（与前端 boxHash 逐位等价）。"""
    im = img.convert("RGB")
    w, h = im.size
    px = im.load()
    grid = []
    for ry in range(8):
        y0, y1 = (ry * h) // 8, ((ry + 1) * h) // 8
        row = []
        for rx in range(9):
            x0, x1 = (rx * w) // 9, ((rx + 1) * w) // 9
            total = 0
            n = 0
            for y in range(y0, y1):
                for x in range(x0, x1):
                    r, g, b = px[x, y]
                    total += r * 299 + g * 587 + b * 114
                    n += 1
            row.append(total // (n * 1000) if n else 0)
        grid.append(row)

    bits = ""
    for ry in range(8):
        for rx in range(8):
            bits += "1" if grid[ry][rx] > grid[ry][rx + 1] else "0"
    return format(int(bits, 2), "016x")


def thumb_bytes(img: Image.Image) -> bytes:
    """长边 1080、JPEG q80 的缩略图（与设计约束一致：只存缩略图）。"""
    w, h = img.size
    scale = 1080 / max(w, h)
    if scale < 1:
        img = img.resize((int(w * scale), int(h * scale)), Image.LANCZOS)
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=80, optimize=True)
    return buf.getvalue()


def prep(name: str, img: Image.Image):
    data = thumb_bytes(img)
    thumb = Image.open(io.BytesIO(data))
    sha = hashlib.sha256(data).hexdigest()[:32]
    path = os.path.join(OUT, name + ".jpg")
    with open(path, "wb") as f:
        f.write(data)
    print(f"{name}\t{len(data)}\t{sha}\t{box_dhash(thumb)}")
    return path


def main():
    print("name\tbytes\tsha256_32\tbox_dhash")
    for key, seed in SEEDS:
        r = requests.get(f"https://picsum.photos/seed/{seed}/900/1200", timeout=30, allow_redirects=True)
        r.raise_for_status()
        img = Image.open(io.BytesIO(r.content))
        prep("img_" + key, img)

    # 同图重压缩：模拟"连拍/微信压缩副本"，精确哈希不同但感知哈希应完全一致
    r = requests.get("https://picsum.photos/seed/precall-a/900/1200", timeout=30, allow_redirects=True)
    r.raise_for_status()
    img = Image.open(io.BytesIO(r.content)).convert("RGB")
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=35)
    dup = Image.open(io.BytesIO(buf.getvalue()))
    prep("img_a_recompressed", dup)


if __name__ == "__main__":
    main()

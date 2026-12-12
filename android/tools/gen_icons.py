"""把 ~/Pictures/蔡徐坤头像 里的图片做成 Android 自适应图标 + 应用内选择用的缩略图，并生成 Kotlin 列表和 manifest 里的 activity-alias。
用法：python3 tools/gen_icons.py <图片文件夹>"""
import glob, os, sys, subprocess
from PIL import Image

SRC = sys.argv[1]
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app/src/main/res")
files = sorted(glob.glob(os.path.join(SRC, "*.jpg")) + glob.glob(os.path.join(SRC, "*.png")) + glob.glob(os.path.join(SRC, "*.jpeg")))
for d in ("drawable-xxhdpi", "mipmap-xxhdpi", "mipmap-anydpi-v26"):
    for old in glob.glob(os.path.join(RES, d, "*kun_*")):
        os.remove(old)
names = []
for f in files:
    n = "kun_" + os.path.splitext(os.path.basename(f))[0]
    im = Image.open(f).convert("RGB")
    s = min(im.size)
    im = im.crop(((im.width - s) // 2, (im.height - s) // 2, (im.width - s) // 2 + s, (im.height - s) // 2 + s))
    # 自适应图标的背景层：108dp × 3 = 324 px（xxhdpi），四周会被桌面的形状裁掉一圈
    im.resize((324, 324), Image.LANCZOS).save(os.path.join(RES, "drawable-xxhdpi", n + ".webp"), "WEBP", quality=82)
    # Android 7 及以下用的老式方形图标：48dp × 3 = 144 px
    im.resize((144, 144), Image.LANCZOS).save(os.path.join(RES, "mipmap-xxhdpi", "ic_" + n + ".webp"), "WEBP", quality=85)
    with open(os.path.join(RES, "mipmap-anydpi-v26", "ic_" + n + ".xml"), "w") as fh:
        fh.write('<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                 f'    <background android:drawable="@drawable/{n}"/>\n    <foreground android:drawable="@android:color/transparent"/>\n</adaptive-icon>\n')
    names.append(n)

# Kotlin：图标列表（第 0 个是默认图标）
kt = ["package app.aiyixia", "", "// 由 tools/gen_icons.py 生成，不要手改", "object IconList {",
      "    /** (activity-alias 名, 预览图) */", "    val ALL: List<Pair<String, Int>> = listOf(",
      '        "app.aiyixia.IconDefault" to R.drawable.icon_default_preview,']
for n in names:
    kt.append(f'        "app.aiyixia.Icon_{n}" to R.drawable.{n},')
kt += ["    )", "}", ""]
open(os.path.join(ROOT, "app/src/main/java/app/aiyixia/IconList.kt"), "w").write("\n".join(kt))

# manifest 片段
al = []
for n in names:
    al.append(f'''        <activity-alias android:name=".Icon_{n}" android:targetActivity=".MainActivity" android:enabled="false"
            android:exported="true" android:icon="@mipmap/ic_{n}" android:roundIcon="@mipmap/ic_{n}" android:label="@string/app_name">
            <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
        </activity-alias>''')
open(os.path.join(ROOT, "tools/aliases.xml"), "w").write("\n".join(al) + "\n")
print(len(names), "icons")

tpl = open(os.path.join(ROOT, "tools/AndroidManifest.template.xml")).read()
open(os.path.join(ROOT, "app/src/main/AndroidManifest.xml"), "w").write(tpl.replace("@ALIASES@", "\n".join(al)))
print("manifest written")

#!/usr/bin/env python3
"""Generate the Android interface page from src/ui and copy the icon.

The Android page is the same Neon interface as the desktop app, built with the
same marker logic as build/build.py, plus the Android layer in src/ui/android
(mobile layout: bottom tabs, touch controls, safe areas). Nothing is duplicated
in the repository: the generated page is written to assets/ before the build.

Usage: python3 android/gen_assets.py
"""

import importlib.util
import json
import os
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ANDROID = os.path.join(ROOT, "android")
ASSETS = os.path.join(ANDROID, "app", "src", "main", "assets")
RES = os.path.join(ANDROID, "app", "src", "main", "res")

# Direct bridge: replaces fetch('/api/...') with calls into the Java backend.
# The app has no local HTTP server and no external host.
BRIDGE = '''<script>(function(){
  if(!window.KoeBridge) return;
  function wrap(txt){return {ok:true,status:200,text:function(){return Promise.resolve(txt)},json:function(){try{return Promise.resolve(JSON.parse(txt))}catch(e){return Promise.reject(e)}}}};
  window.fetch=function(url,opts){
    var u=String(url||'');
    var i=u.indexOf('/api/');
    if(i<0) return Promise.reject(new Error('offline'));
    var path=u.substring(i+5);
    var method=(opts&&opts.method)||'GET';
    var body=(opts&&typeof opts.body==='string')?opts.body:'';
    try{return Promise.resolve(wrap(KoeBridge.api(method,path,body)))}
    catch(e){return Promise.resolve(wrap(JSON.stringify({error:String(e&&e.message||e)})))}
  };
})();</script>'''

VIEWPORT = '<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">\n<meta name="theme-color" content="#050722">'


def load_build_module():
    spec = importlib.util.spec_from_file_location("koedl_build", os.path.join(ROOT, "build", "build.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def main():
    build = load_build_module()
    with open(os.path.join(ROOT, "build", "manifest.json"), "rb") as handle:
        version = str(json.loads(handle.read().decode("utf-8"))["version"])

    # CSS and JS are kept in separate files inside src/ui/android.
    css = "\n".join(
        build.read_text("src/ui/android/" + name)
        for name in sorted(os.listdir(os.path.join(ROOT, "src", "ui", "android")))
        if name.endswith(".css")
    )
    js = "\n".join(
        build.read_text("src/ui/android/" + name)
        for name in sorted(os.listdir(os.path.join(ROOT, "src", "ui", "android")))
        if name.endswith(".js")
    )

    html = build.expand(build.read_text("src/ui/index-neon.html"), version, origin="src/ui/index-neon.html")
    html = html.replace('<meta name="viewport" content="width=device-width,initial-scale=1">', VIEWPORT, 1)
    html = html.replace("<head>", "<head>" + BRIDGE, 1)
    html = html.replace("<body data-tab=\"links\" data-ui=\"neon\">", "<body class=\"android\" data-tab=\"links\" data-ui=\"neon\">", 1)
    html = html.replace("</head>", "<style>\n" + css + "\n</style></head>", 1)
    html = html.replace("</body>", "<script>\n" + js + "\n</script></body>", 1)

    os.makedirs(ASSETS, exist_ok=True)
    # Drop old generated pages (Classic / Neon without the Android layer).
    for stale in ("index.html", "index-neon.html"):
        path = os.path.join(ASSETS, stale)
        if os.path.exists(path):
            os.remove(path)
    with open(os.path.join(ASSETS, "index-android.html"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write(html)
    print("wrote    assets/index-android.html (%d bytes)" % len(html.encode("utf-8")))

    icon_dst = os.path.join(RES, "mipmap-xxxhdpi")
    os.makedirs(icon_dst, exist_ok=True)
    shutil.copyfile(os.path.join(ROOT, "assets", "logo.png"), os.path.join(icon_dst, "ic_launcher.png"))
    print("wrote    res/mipmap-xxxhdpi/ic_launcher.png")
    return 0


if __name__ == "__main__":
    sys.exit(main())

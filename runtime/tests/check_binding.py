"""Guard the UID check boundary observed on Android 16. Also test on a device."""
from pathlib import Path
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
src = (root / "src/dev/miuin/runtime/RuntimeService.java").read_text(encoding="utf-8")
bind = src.split("public IBinder onBind(", 1)[1].split("return binder;", 1)[0]
assert "verifyCaller(" not in bind and "getCallingUid(" not in bind
assert "RuntimeProtocol.ACTION_BIND" in bind
transaction = src.split("protected boolean onTransact(", 1)[1].split("private void handleHandshake", 1)[0]
assert "RuntimeProtocol.TX_WORKSPACE" in transaction
for method in ("handleHandshake(", "handleRun(", "handleCancel(", "handleWorkspace("):
    assert transaction.index("verifyCaller();") < transaction.index(method)
manifest = ET.parse(root / "AndroidManifest.xml")
ns = "{http://schemas.android.com/apk/res/android}"
permission = "dev.miuin.runtime.permission.BIND_RUNTIME"
assert any(p.get(ns+"name") == permission and p.get(ns+"protectionLevel") == "signature"
           for p in manifest.findall("permission"))
assert any(s.get(ns+"name") == "dev.miuin.runtime.RuntimeService" and s.get(ns+"permission") == permission
           for s in manifest.findall("application/service"))
print("PASS: signature permission at bind, UID verification in every business transaction")

#!/usr/bin/env python3
"""Build a screen-capture OCR variant on top of the original photo OCR project.

This does not change PhotoTextAndroid.zip: the original photo picker remains
available from the new launch screen.
"""
from pathlib import Path
import shutil
import xml.etree.ElementTree as ET

repo = Path(__file__).resolve().parents[1]
project = repo / "PhotoTextAndroid"
main = project / "app" / "src" / "main"
source_dir = main / "java" / "io" / "github" / "phototext"
source_dir.mkdir(parents=True, exist_ok=True)

for file in (repo / "overlay" / "src").glob("*.java"):
    shutil.copyfile(file, source_dir / file.name)
    print("Added", file.name)

service_xml = main / "res" / "xml"
service_xml.mkdir(parents=True, exist_ok=True)
(service_xml / "screen_ocr_service.xml").write_text(
    """<?xml version="1.0" encoding="utf-8"?>
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:notificationTimeout="100"
    android:canTakeScreenshot="true"
    android:description="@string/screen_ocr_description" />
""", encoding="utf-8"
)

values = main / "res" / "values"
values.mkdir(parents=True, exist_ok=True)
(values / "strings.xml").write_text(
    """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="screen_ocr_service_label">Текст с экрана: плавающая кнопка</string>
    <string name="screen_ocr_description">По нажатию на плавающую кнопку создаёт снимок экрана, распознаёт выбранный фрагмент на телефоне и копирует текст в буфер обмена. Не отслеживает действия пользователя и не отправляет снимки в интернет.</string>
</resources>
""", encoding="utf-8"
)

manifest = main / "AndroidManifest.xml"
ET.register_namespace("android", "http://schemas.android.com/apk/res/android")
tree = ET.parse(manifest)
root = tree.getroot()
app = root.find("application")
if app is None:
    raise RuntimeError("Missing application in AndroidManifest.xml")
A = "{http://schemas.android.com/apk/res/android}"
app.set(A + "label", "Текст с экрана")

# Android 14+ requires an explicit foreground-service type for targetSdk 35.
# The continuous notification is optional and user-initiated in the launcher.
for permission in (
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"):
    if not any(node.get(A + "name") == permission
               for node in root.findall("uses-permission")):
        root.insert(0, ET.Element("uses-permission", {A + "name": permission}))

keep_alive = ET.SubElement(app, "service", {
    A + "name": ".KeepAliveService",
    A + "exported": "false",
    A + "foregroundServiceType": "specialUse",
})
ET.SubElement(keep_alive, "property", {
    A + "name": "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE",
    A + "value": "User-enabled continuous floating text selection control",
})

for activity in app.findall("activity"):
    if activity.get(A + "name") == ".MainActivity":
        for filt in list(activity.findall("intent-filter")):
            activity.remove(filt)

launcher = ET.SubElement(app, "activity", {
    A + "name": ".OverlayLauncherActivity",
    A + "exported": "true",
})
filter_main = ET.SubElement(launcher, "intent-filter")
ET.SubElement(filter_main, "action", {A + "name": "android.intent.action.MAIN"})
ET.SubElement(filter_main, "category", {A + "name": "android.intent.category.LAUNCHER"})

service = ET.SubElement(app, "service", {
    A + "name": ".ScreenOcrService",
    A + "label": "@string/screen_ocr_service_label",
    A + "permission": "android.permission.BIND_ACCESSIBILITY_SERVICE",
    A + "exported": "true",
})
filt = ET.SubElement(service, "intent-filter")
ET.SubElement(filt, "action", {
    A + "name": "android.accessibilityservice.AccessibilityService"
})
ET.SubElement(service, "meta-data", {
    A + "name": "android.accessibilityservice",
    A + "resource": "@xml/screen_ocr_service",
})
tree.write(manifest, encoding="utf-8", xml_declaration=True)
print("Android manifest and accessibility metadata updated")

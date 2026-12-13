"""Create isolated client configurations and readable per-run logs."""

from pathlib import Path
import argparse
import shutil
import xml.etree.ElementTree as ET

p = argparse.ArgumentParser()
p.add_argument("run")
p.add_argument("--writer", choices=["true", "false"])
p.add_argument("--ignore-time", action="store_true")
a = p.parse_args()
client = Path(__file__).resolve().parents[3]
out = client / "playtest"
out.mkdir(exist_ok=True)
for name in ["systemconfig.xml", "option.xml"]:
    target = out / (name + ".before")
    if not target.exists():
        shutil.copy2(client / name, target)
tree = ET.parse(client / "systemconfig.xml")
root = tree.getroot()
root.find("logging/debuglogfilebasename_client").set("value", f"playtest/Client.{a.run}.log")
root.find("logging/uilogfilebasename").set("value", f"playtest/ui.{a.run}.apl")
if a.writer is not None:
    ET.SubElement(root.find("dev"), "useGfxWriter2", value=a.writer)
if a.ignore_time:
    ET.SubElement(root.find("dev"), "IgnoreServerTime", value="true")
tree.write(client / "systemconfig.playtest.xml", encoding="utf-8", xml_declaration=True)
option = ET.parse(client / "option.sm1.bak")
option.getroot().find("Option/Resolution").set("value", "(1280, 720 )")
option.getroot().find("Option/ScreenMode").set("value", "0")
option.write(client / "option.xml", encoding="utf-16", xml_declaration=False)
print("Prepared " + a.run + " at 1280x720; separate logs in playtest")

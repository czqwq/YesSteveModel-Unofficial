"""Generate controlled real-model fixtures for HandLoopCheck and the separate client capture."""
from pathlib import Path
import json

root = Path("tmp/hand-loop-fixtures")
root.mkdir(exist_ok=True)
boy = Path("src/main/resources/assets/ysmu/builtin/misc/3_default_boy")
geo = json.loads((boy / "models/main.json").read_text(encoding="utf-8-sig"))
arm = next(b["name"] for b in geo["minecraft:geometry"][0]["bones"] if "rightarm" in b["name"].lower())
for name, origin in [("review_hand_old", "2.4.2-snapshot-21"),
                     ("review_hand_new", "2.4.2-snapshot-32"),
                     ("review_hand_fallback", "2.4.2-snapshot-21"),
                     ("review_hand_unversioned", None)]:
    dest = root / name
    dest.mkdir(exist_ok=True)
    for target, source in [("main.json", "models/main.json"), ("arm.json", "models/arm.json"), ("skin.png", "textures/blue.png")]:
        (dest / target).write_bytes((boy / source).read_bytes())
    animations = {}
    if not name.endswith("fallback"):
        for clip, loop in [("hold_mainhand:bow", False), ("hold_offhand:bow", False),
                           ("use_mainhand:bow", False), ("swing_hand", True)]:
            animations[clip] = {"loop": loop, "animation_length": .5,
                                "bones": {arm: {"rotation": {"0": [0, 0, 0], "0.25": [45, 0, 0], "0.5": [0, 0, 0]}}}}
    (dest / "hand.animation.json").write_text(json.dumps({"animations": animations}), encoding="utf-8")
    manifest = {"spec": 2, "metadata": {"name": name}, "properties": {"originVer": origin, "default_texture": "skin"},
                "files": {"player": {"model": {"main": "main.json", "arm": "arm.json"},
                                     "animation": {"arm": "hand.animation.json"}, "texture": ["skin.png"]}}}
    if origin is None:
        del manifest["properties"]["originVer"]
    (dest / "ysm.json").write_text(json.dumps(manifest), encoding="utf-8")

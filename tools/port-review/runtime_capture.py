"""Prepare or verify one isolated YSMU integrated-server capture. Never starts the game."""

import argparse
import csv
import json
from pathlib import Path
import re
import shutil
import sys

ROOT = Path(__file__).resolve().parents[2]
BUILTIN = ROOT / "src/main/resources/assets/ysmu/builtin/misc/4_default_controllers"
MODEL = "review_runtime"
LOCKED = "review_locked"


def edit(path, mutate):
    value = json.loads(path.read_text(encoding="utf-8-sig"))
    mutate(value)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def manifest(doc):
    doc.update(owner="ysmu", name=MODEL)
    doc["metadata"]["name"] = MODEL
    doc["properties"]["merge_multiline_expr"] = True
    doc["files"]["player"]["physics"] = "physics.json"


def geometry(doc):
    bones = doc["minecraft:geometry"][0]["bones"]
    bones.extend([
        {"name": "ReviewMarker", "parent": "Root", "pivot": [0, 20, 0],
         "cubes": [{"origin": [-1, 19, -1], "size": [2, 2, 2], "uv": [0, 0]}]},
        {"name": "ReviewControl", "parent": "Root", "pivot": [0, 30, 0]},
        {"name": "ReviewDynamic", "parent": "Root", "pivot": [6, 24, 0]},
    ])


def controllers(doc):
    # No initial_state. The disabled first state, duplicate destinations and repeated animation
    # references make an unordered or last-value-only implementation fail the live pose check.
    doc["animation_controllers"]["player.parallel_1"] = {
        "states": {
            "disabled": {},
            "default": {
                "on_entry": ["v.review_enter =", None, "1;"],
                "on_exit": ["v.review_exit =", "2;"],
                "transitions": [{"ready": "v.review_enter == 1"}, {"ready": "false"}],
            },
            "ready": {"animations": [
                {"review_probe": "v.review_exit == 2"},
                {"review_probe": "false"},
            ]},
        },
    }


def animations(doc):
    doc["animations"]["review_probe"] = {
        "loop": True, "animation_length": 1, "bones": {"ReviewControl": {"position": [0, 4, 0]}}
    }


PICKER_SHOTS = (
    "browser", "search", "hover", "idle", "pages", "skin", "pose", "dragged",
    "reset", "stopped", "sleep", "horse", "pig", "boat", "return",
)


def prepare_picker(model):
    """Expand only the isolated fixture. Preserve the original atlas dimensions and transparency."""
    from PIL import Image, ImageOps

    colors = {
        "zz_amber": ("#5d1807", "#ffd16c"),
        "zz_cyan": ("#063b57", "#74e9ff"),
        "zz_lime": ("#235505", "#d9ff7d"),
        "zz_violet": ("#55085a", "#f44cff"),
    }
    with Image.open(model / "textures/texture.png") as original:
        source = original.convert("RGBA")
    luminance = ImageOps.grayscale(source)
    for name, palette in colors.items():
        variant = ImageOps.colorize(luminance, *palette)
        variant.putalpha(source.getchannel("A"))
        variant.save(model / f"textures/{name}.png")

    def add_skins(doc):
        doc["properties"]["default_texture"] = "texture"
        doc["metadata"]["authors"].append({"name": "Fixture", "role": "review"})
        doc["files"]["player"]["texture"].extend({"uv": f"textures/{name}.png"} for name in colors)

    def add_pose(doc):
        doc["animations"]["picker_pose"] = {
            "loop": True, "animation_length": 1,
            "bones": {
                "UpBody": {"rotation": [0, 0, 15]},
                "LeftArm": {"rotation": [0, 0, -85]},
                "RightArm": {"rotation": [0, 0, 85]},
            },
        }
        doc["animations"]["——picker_section"] = {"loop": True, "animation_length": 1}

    def label(doc):
        doc.update({
            "metadata.name": "Picker Violet",
            "metadata.tips": "Moonlit picker fixture",
            "metadata.authors.2.name": "PrismSmith",
        })
        doc.update({f"files.player.texture.{name}": name[3:].title() for name in colors})

    edit(model / "ysm.json", add_skins)
    edit(model / "animations/main.animation.json", add_pose)
    for language in (model / "lang").glob("*.json"):
        edit(language, label)


def prepare_commands(game, model, restricted):
    """Keep texture first in source and lexical order. The command must prefer the declared second skin."""
    amber = model / "textures/zz_amber.png"
    if not amber.exists():
        shutil.copyfile(model / "textures/texture.png", amber)

    def declare_default(doc):
        textures = doc["files"]["player"]["texture"]
        if not any(row["uv"] == "textures/zz_amber.png" for row in textures):
            textures.append({"uv": "textures/zz_amber.png"})
        doc["properties"]["default_texture"] = "zz_amber"

    edit(model / "ysm.json", declare_default)
    locked = game / "config/ysmu/auth" / LOCKED
    shutil.copytree(BUILTIN, locked)

    def separate_identity(doc):
        doc.update(owner="ysmu", name=LOCKED)
        doc["metadata"]["name"] = LOCKED
        doc["properties"]["default_texture"] = "texture"

    edit(locked / "ysm.json", separate_identity)
    # RestrictedAuth is the asset gate. An auth/ entry alone only prevents the player selecting the
    # model. Withhold the ordinary payload to require a detached administrative preview.
    if restricted:
        (game / "config/ysmu.cfg").write_text("ysm_sync {\n    B:RestrictedAuth=true\n}\n", encoding="utf-8")
    (game / ".ysmu-command-review").write_text("Isolated YSMU command fixture\n", encoding="utf-8")


def verify_commands(log, base, restricted=False, preview=False):
    tag = "[YSMU-DEBUG][COMMANDS]"
    header = re.search(re.escape(tag) + r" START player=(\S+) replacement=(\S+)", log)
    require(header and tag + " FAIL" not in log, "Missing or failed command probe")
    require(0 <= log.find("[YSMU-DEBUG][RUNTIME] PASS replacement") < header.start(),
            "Commands interrupted the runtime replacement check")
    if restricted:
        require(log.count(tag + " restricted assets=true") == 1,
                "Restricted asset gate was not enabled on the integrated server")
        if preview:
            isolated = re.findall(r"\[YSMU-DEBUG\]\[PREVIEW\] admin isolated model=review_locked "
                                  r"detachedDraws=(\d+) registered=false granted=false\b", log[:header.start()])
            require(len(isolated) == 1 and int(isolated[0]) > 0,
                    "Restricted thumbnail was not verified through the isolated administrator source")
    player, replacement = header.groups()
    expected = [
        "ping", f"model set {player} {MODEL} -", f"model disable {player} true", f"model disable {player} false",
        f"model set {player} {LOCKED} -", f"auth {player} add {LOCKED}", f"model set {player} {LOCKED} -",
        f"auth {player} remove {LOCKED}", f"auth {player} add {LOCKED}", f"model set {player} {LOCKED} -",
        f"auth {player} clear", f"export {MODEL}", f"export-all local:{MODEL}",
    ]
    sent = re.findall(re.escape(tag) + r" send /ysm ([^\r\n]+)", log)
    require(sent == expected, f"Unexpected command sequence: {sent}")
    for marker in ["items iron_pickaxe=pickaxe iron_axe=axe", "ping version=",
                   f"default texture=ysmu:{MODEL}/zz_amber.png", "unauthorized assignment refused",
                   "remove reset=ysmu:default locked=true", "clear reset=ysmu:default locked=true",
                   "Export-all: total=1, success=1, failed=0, skipped=0, unprocessed=0",
                   f"PASS commands={len(expected)} replacement={replacement} intent="]:
        require(log.count(tag + " " + marker) == 1, f"Missing or repeated command result: {marker}")
    flags = re.findall(re.escape(tag) + r" disabled=(true|false) intent=(\d+) vanilla=(\d+) custom=(\d+)", log)
    require(len(flags) == 2 and flags[0][0] == "true" and flags[1][0] == "false"
            and flags[0][1] == flags[1][1] and int(flags[0][1]) > 0
            and int(flags[0][2]) >= 3 and flags[0][3] == flags[1][2] == "0" and int(flags[1][3]) >= 3,
            f"Disable lost the producer or did not switch render paths: {flags}")
    files = {"single": base / "shots/export-single.mxc",
             "batch": base / "game/config/ysmu/export/local/review_runtime.mxc"}
    for kind, path in files.items():
        receipt = re.search(re.escape(tag) + f" export={kind} " + r"bytes=(\d+) identity=ysmu/review_runtime "
                            r"thumbnail=156x270 physics=true pose=4 repeated=2", log)
        require(receipt and path.is_file() and path.stat().st_size == int(receipt[1]),
                f"Missing or incomplete {kind} MXC export")
        with path.open("rb") as stream:
            require(stream.read(10) == b"\xef\xbb\xbfYSGP2\n\n", f"Invalid {kind} MXC header")
    require(list(files["batch"].parent.iterdir()) == [files["batch"]], "Unexpected exports or staging files")
    print(f"COMMAND_CAPTURE_RESULT pass commands={len(sent)} intent={flags[0][1]} exports={len(files)}")


def verify_picker(log, directory, preview, offscreen):
    from PIL import Image, ImageChops, ImageDraw

    tag = "[YSMU-DEBUG][PICKER]"
    header = re.search(re.escape(tag) + r" START screen=(\d+)x(\d+) origin=(-?\d+),(-?\d+) scale=(\d+)", log)
    require(header and tag + " FAIL" not in log, "Missing or failed picker probe")
    require(tag + " search path=true author=true tips=true localized=true folder=true" in log,
            "Missing picker search checks")
    for enabled, marker in ((preview, "[YSMU-DEBUG][PREVIEW] PASS"), (offscreen, "[YSMU-DEBUG][OFFSCREEN] PASS")):
        if enabled:
            require(0 <= log.find(marker) < header.start(), "Picker ran before the previous runtime probes")
    complete = tag + " PASS search, hover, paging, skin, animation, reset, mounts, cleanup shots=" + str(len(PICKER_SHOTS))
    require(header.start() < log.find(complete) < log.find("[YSMU-DEBUG][RUNTIME] PASS replacement"),
            "Missing picker completion before model replacement")
    states = re.findall(re.escape(tag) + r" shot=(\w+) frames=(\d+) animation=(\S*) texture=(\S*) interactive=(true|false)", log)
    require(tuple(row[0] for row in states) == PICKER_SHOTS, f"Unexpected picker shot sequence: {states}")
    expected_clips = {"idle": "idle", "pages": "idle", "skin": "idle", "pose": "picker_pose",
                      "dragged": "picker_pose", "reset": "picker_pose", "stopped": "idle", "sleep": "sleep",
                      "horse": "ride", "pig": "ride_pig", "boat": "boat"}
    for label, frames, animation, texture, interactive in states:
        require(int(frames) >= 5, f"Unsettled screen for {label}")
        if label not in expected_clips:
            continue
        require(animation == expected_clips[label], f"{label} controller played {animation!r}")
        require((interactive == "true") == (animation != "idle"), f"Unexpected sound interaction for {label}")
        expected_texture = "texture" if label in ("idle", "pages") else "zz_violet"
        require(texture.endswith("/" + expected_texture + ".png"), f"{label} has unexpected texture {texture}")

    gui_w, gui_h, x, y, scale = map(int, header.groups())
    require(scale > 0 and x >= 0 and y >= 0, "Picker capture needs a GUI size of at least 420x235")
    images = {}
    contact = Image.new("RGB", (3 * 432, ((len(PICKER_SHOTS) + 2) // 3) * 264), "#182028")
    draw = ImageDraw.Draw(contact)
    for index, label in enumerate(PICKER_SHOTS):
        path = directory / f"picker_{label}.png"
        with Image.open(path) as source:
            require(source.format == "PNG" and (source.width + scale - 1) // scale == gui_w
                    and (source.height + scale - 1) // scale == gui_h, f"Wrong screenshot size or format for {label}")
            image = source.convert("RGB")
        images[label] = image
        thumb = image.copy()
        thumb.thumbnail((427, 240))
        left, top = 432 * (index % 3), 264 * (index // 3)
        draw.text((left + 5, top + 3), label, fill="#ffffff")
        contact.paste(thumb, (left + 2, top + 20))

    def region(label, box):
        x1, y1, x2, y2 = box
        return images[label].crop(((x + x1) * scale, (y + y1) * scale, (x + x2) * scale, (y + y2) * scale))

    # Crop out side columns, text and buttons. A changed tooltip or an advancing game clock cannot
    # substitute for changed model pixels against the opaque background of the central viewport.
    center = (94, 21, 298, 234)
    changes = {}

    def changed(first, second, box=center, component=""):
        difference = ImageChops.difference(region(first, box), region(second, box)).convert("L")
        fraction = sum(difference.histogram()[20:]) / (difference.width * difference.height)
        require(fraction > 0.003, f"{first} -> {second} changed too few viewport pixels ({fraction:.5f})")
        changes[first + "-" + second + component] = round(fraction, 4)

    changed("browser", "search", (143, 28, 415, 211))
    changed("idle", "pages", (5, 27, 85, 213), "-clips")
    changed("idle", "pages", (306, 5, 416, 212), "-skins")
    changed("pages", "skin")
    changed("skin", "pose")
    changed("dragged", "reset")
    changed("pose", "reset")
    changed("reset", "stopped")
    changed("stopped", "sleep")
    changed("sleep", "horse")
    changed("horse", "pig")
    changed("pig", "boat")
    violet = region("skin", center)
    purple_pixels = sum(b > 65 and b > g + 24 and r > g + 20 for r, g, b in violet.getdata())
    require(purple_pixels > violet.width * violet.height // 250, "Violet skin did not appear in the model viewport")
    contact.save(directory.parent.parent / "picker-contact.png")
    print(f"PICKER_CAPTURE_RESULT pass screenshots={len(images)} violet={purple_pixels} changes={changes}")
    return len(images)


def prepare(base, picker=False, commands=False, restricted=False):
    # Every capture gets its own fresh game directory, configuration, save and logs.
    base.mkdir(parents=True, exist_ok=False)
    model = base / "game/config/ysmu/custom" / MODEL
    shutil.copytree(BUILTIN, model)
    edit(model / "ysm.json", manifest)
    edit(model / "models/main.json", geometry)
    edit(model / "controller/main_controllers.json", controllers)
    edit(model / "animations/main.animation.json", animations)
    if picker:
        prepare_picker(model)
    if commands:
        prepare_commands(base / "game", model, restricted)
    physics = {
        "gravity": [0, "-10 + query.health * 0.01", 0],
        "colliders": [{"bone": "Root", "shape": {"type": "sphere", "radius": 0.1}}],
        "chains": [{"root_bone": "ReviewDynamic", "radius": 0.05, "endpoint_offset": [0, -0.2, 0]}],
    }
    (model / "physics.json").write_text(json.dumps(physics), encoding="utf-8")
    (base / "shots").mkdir()
    print(f"Dedicated capture game directory: {base / 'game'}")
    print(f"YSMU_DEBUG_CAPTURE={base / 'shots'}")
    print(f"YSMU_DEBUG_MODELS={MODEL},misc/4_default_controllers")
    print("YSMU_DEBUG_RUNTIME=1 YSMU_DEBUG_FEATURES=0 YSMU_DEBUG_RENDER_STATE=1 YSMU_DEBUG_ATTACK=1")


def require(ok, detail):
    if not ok:
        raise ValueError(detail)


def verify(base, preview=False, offscreen=False, picker=False, commands=False, restricted=False):
    sys.path.insert(0, str(ROOT / "tools/physics_recording"))
    from recording import records

    raw = (base / "client.log").read_bytes()
    log = raw.decode("utf-16" if raw.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8", errors="replace")
    for marker in ["BUILD SUCCESSFUL", "server=<integrated>", "[YSMU-DEBUG] all models captured, exiting",
                   "[YSMU-DEBUG][RUNTIME] PASS replacement released previous physics"]:
        require(marker in log, f"Missing completion marker: {marker}")
    for error in ["[YSMU-DEBUG] harness failed", "screenshot failed", "never became ready",
                  "no registered model matches", "[YSMU-DEBUG][RUNTIME] FAIL", "forcing the JVM exit"]:
        require(error not in log, f"Capture reported: {error}")
    for name in ["ATTACK", "RENDER-STATE"]:
        results = re.findall(r"\[YSMU-DEBUG\]\[" + name + r"\].*RESULT pass=(\d+) fail=(\d+)", log)
        require(len(results) == 1 and int(results[0][0]) > 0 and int(results[0][1]) == 0,
                f"{name} results: {results}")
    overlay = re.search(r"overlay draws=(\d+) layers=(\d+) controller=true bodies=3 joints=1", log)
    require(overlay and overlay[1] == overlay[2] and int(overlay[1]) >= 2, "Missing live overlay checks")
    screenshots = base / "shots/screenshots"
    if offscreen:
        require("[YSMU-DEBUG][OFFSCREEN] PASS first person, HUD hidden, zero body draws" in log,
                "Missing first-person physics acceptance")
        require((screenshots / "runtime_offscreen.png").is_file(), "Missing first-person screenshot")
    if preview:
        require("[YSMU-DEBUG][PREVIEW] PASS generated and received 156x270 model card" in log,
                "Missing preview repair result")
        require((screenshots / "runtime_preview.png").is_file(), "Missing preview image screenshot")
        result = re.search(r"Preview repair completed total=(\d+) success=(\d+) failed=(\d+) skipped=(\d+) unprocessed=(\d+)", log)
        require(result and int(result[2]) > 0 and result[3] == result[5] == "0",
                "Preview repair skipped completion or reported errors")

    with (base / "shots/head_results.tsv").open(encoding="utf-8-sig", newline="") as stream:
        heads = [row for row in csv.DictReader(stream, delimiter="\t")
                 if row["model"] == "misc/4_default_controllers"]
    poses = ("neutral", "look_up", "look_down", "turn_left", "turn_right")
    require([row["item"] for row in heads] == [*poses, "PITCH_RANGE", "YAW_RANGE"]
            and heads[0]["verdict"] == "BASELINE"
            and all(row["verdict"] == "PASS" for row in heads[1:]), f"Head rotations: {heads}")
    for row, expected in zip(heads[-2:], (80.0, -140.0)):
        require(float(row["expectedDeg"]) == expected
                and abs(float(row["correctedOrRawDeg"]) - expected) <= abs(expected) * 0.15,
                f"Unexpected head sweep: {row}")
    print(f"HEAD_CAPTURE_RESULT pass pitch={heads[-2]['correctedOrRawDeg']} yaw={heads[-1]['correctedOrRawDeg']}")
    names = [p for p in screenshots.glob("model1_shot*.png")]
    require(len(names) == 7, f"Expected 7 camera shots, found {len(names)}")
    names.extend(screenshots / f"model1_head{i}_{pose}.png" for i, pose in enumerate(poses))
    for shot, clip in ((4, "walk"), (5, "run")):
        require(re.search(rf"\[YSMU-DEBUG\]\[LOCO\] shot={shot} .*mainState={clip} clip={clip}\b", log),
                f"Expected {clip} in camera shot {shot}")
    require("PASS authored default sword combo enters attack1/attack2/attack3" in log,
            "The shipped default controllers did not complete the sword combo")
    names.extend(screenshots / f"model1_attack_{pose}.png" for pose in ("empty", "sword", "combo"))
    for path in [screenshots / "runtime_physics.png", *names]:
        with path.open("rb") as png:
            require(png.read(8) == b"\x89PNG\r\n\x1a\n", f"Invalid screenshot: {path}")
    directory = base / "game/config/ysmu/physics-recordings"
    files = list(directory.glob("*.jsonl"))
    require(len(files) == (2 if offscreen else 1) and not list(directory.glob("*.part")),
            "Missing completed physics recording")
    for recording in files:
        with recording.open("rb") as stream:
            rows = list(records(stream))
        header, end = rows[0], rows[-1]
        require(header["model_id"] == f"ysmu/{MODEL}" and header["source"] == "WORLD", "Unexpected recording owner")
        require(len(header["bodies"]) == 3 and len(header["joints"]) == 1, "Unexpected physics layout")
        require(end["reason"] == "SAMPLE_LIMIT" and end["samples"] == 12 and end["events"] == 0,
                f"Recording did not complete successfully: {end}")
        samples = rows[1:-1]
        require(any(row["animations"] for row in samples), "No controller playback recorded")
        require(any(abs(row["gravity"][1] + 9.8) < 1e-4 for row in samples), "Dynamic gravity expression not sampled")
        print(f"Recording: {recording}")
    count = len(names) + 1 + int(preview) + int(offscreen)
    if picker:
        count += verify_picker(log, screenshots, preview, offscreen)
    if commands:
        verify_commands(log, base, restricted, preview)
    print(f"RUNTIME_CAPTURE_RESULT pass overlays={overlay[1]} samples={len(files) * 12} screenshots={count}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "verify"])
    parser.add_argument("directory", type=Path)
    parser.add_argument("--preview", action="store_true", help="Require YSMU_DEBUG_PREVIEW=1 acceptance")
    parser.add_argument("--offscreen", action="store_true", help="Require hidden body physics recording")
    parser.add_argument("--picker", action="store_true", help="Prepare and check YSMU_DEBUG_PICKER=1 (needs Pillow)")
    parser.add_argument("--commands", action="store_true", help="Prepare and check YSMU_DEBUG_COMMANDS=1")
    parser.add_argument("--restricted", action="store_true", help="Withhold locked assets before /ysm auth add (needs --commands)")
    args = parser.parse_args()
    require(not args.restricted or args.commands, "--restricted requires --commands")
    base = args.directory.resolve()
    require((ROOT / "tmp").resolve() in base.parents, "Choose a dedicated subdirectory under the repository tmp/")
    if args.action == "prepare":
        prepare(base, args.picker, args.commands, args.restricted)
        if args.preview:
            print("YSMU_DEBUG_PREVIEW=1")
        if args.offscreen:
            print("YSMU_DEBUG_OFFSCREEN=1")
        if args.picker:
            print("YSMU_DEBUG_PICKER=1")
        if args.commands:
            print("YSMU_DEBUG_COMMANDS=1")
    else:
        verify(base, args.preview, args.offscreen, args.picker, args.commands, args.restricted)

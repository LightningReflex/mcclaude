"""WorldEdit capability and edit matrix on disposable servers (requires --accept-eula)."""

import argparse
import base64
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import platform
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from queue import Queue
from threading import Thread
from uuid import NAMESPACE_DNS, uuid4, uuid5
from zipfile import ZipFile

from smoke_skript_runtime import Mcp, free_port, wait_for, write
from process_test_support import WINDOWLESS


ROOT = Path(__file__).resolve().parents[1]


def check_plans(mcp, world_id, identity, schematic_root, epoch, darwin_schematics=False, geometry=False, terrain=False):
    preview_tool = "worldedit_preview_plan"
    status_tool = "worldedit_operation_status"
    start_tool = "worldedit_execute_plan"

    def command(text):
        response = mcp.call("tools/call", {"name": "send_command",
                            "arguments": {"server": mcp.server, "command": text}})
        return response["content"][0]["text"]

    def check_block(x, y, z, block, expected=True):
        result = command(f"execute if block {x} {y} {z} {block}")
        assert ("Test passed" in result) == expected, result

    def finished(start):
        operation_id = start["operation_id"]

        def terminal():
            observed = mcp.tool(status_tool, operation_id=operation_id)
            return observed if observed["quiesced"] else None

        return wait_for(terminal, f"operation {operation_id}", timeout=20)

    def block(material, **properties):
        spec = {"id": "minecraft:" + material}
        if properties:
            spec["properties"] = properties
        return {"type": "block", "block": spec}

    def bounds(a, b):
        return {"min": a, "max": b}

    def preview(steps):
        return mcp.tool(preview_tool, world_id=world_id, steps=steps)

    def execute(plan, **kwargs):
        return mcp.tool(start_tool, plan_id=plan["plan_id"], idempotency_key=str(uuid4()), **kwargs)

    def inverse(tool, operation):
        return finished(mcp.tool(tool, operation_id=operation["operation_id"], idempotency_key=str(uuid4())))

    def as_other_installation(tool, error, **kwargs):
        original = identity.read_bytes()
        try:
            identity.write_text(json.dumps({"seed": os.urandom(32).hex()}), encoding="utf-8")
            return mcp.tool(tool, error=error, **kwargs)
        finally:
            identity.write_bytes(original)

    command("forceload add 0 0 31 15")
    command("fill 0 109 0 31 109 15 stone")
    command("fill 0 110 0 31 110 15 orange_concrete")
    command("setblock 0 110 0 orange_concrete_powder")
    command("setblock 1 110 0 orange_wool")
    command("setblock 2 110 0 blue_wool")
    command("setblock 0 110 16 orange_concrete")
    orange_palette = [{"block": block(material)["block"], "weight": 1}
                      for material in ("orange_concrete", "orange_wool")]
    mixed = [{"type": "replace", "bounds": bounds([0, 110, 0], [31, 110, 15]),
              "mask": {"type": "material", "materials": ["minecraft:orange_concrete",
                        "minecraft:orange_concrete_powder", "minecraft:orange_wool"]},
              "pattern": {"type": "simplex", "scale": 15, "seed": 7, "entries": orange_palette}}]
    plan = preview(mixed)
    assert plan["max_block_visits"] == 512 and not plan["world_snapshot"], plan
    check_block(0, 110, 0, "orange_concrete_powder")
    check_block(10, 110, 1, "orange_concrete")
    as_other_installation(start_tool, "worldedit_plan_not_found", plan_id=plan["plan_id"], idempotency_key=str(uuid4()))
    key = str(uuid4())
    starting = mcp.tool(start_tool, plan_id=plan["plan_id"], idempotency_key=key)
    # Treat the initial response as lost and recover its operation ID by reusing the key.
    retry = mcp.tool(start_tool, plan_id=plan["plan_id"], idempotency_key=key)
    assert starting["operation_id"] == retry["operation_id"], (starting, retry)
    mcp.tool(start_tool, error="worldedit_plan_consumed", plan_id=plan["plan_id"], idempotency_key=str(uuid4()))
    mcp.tool(start_tool, error="worldedit_idempotency_mismatch", plan_id=plan["plan_id"],
             idempotency_key=key, timeout_ms=1000)
    applied = finished(retry)
    changed = applied["changed_blocks"]
    assert applied["state"] == "completed" and changed == 293 and applied["history_available"], applied
    # Check each sample against an actual palette entry rather than inferring it from a failed wool test.
    seen = set()
    for x, z in ((0, 0), (1, 0), (3, 0), (8, 0), (14, 0), (22, 0), (30, 0), (6, 8), (14, 13), (28, 12)):
        if "Test passed" in command(f"execute if block {x} 110 {z} orange_wool"):
            seen.add("orange_wool")
        else:
            check_block(x, 110, z, "orange_concrete")
            seen.add("orange_concrete")
    assert seen == {"orange_wool", "orange_concrete"}, seen
    check_block(2, 110, 0, "blue_wool")
    check_block(0, 110, 16, "orange_concrete")

    as_other_installation("worldedit_undo_operation", "worldedit_history_unavailable",
                          operation_id=applied["operation_id"], idempotency_key=str(uuid4()))
    undo = inverse("worldedit_undo_operation", applied)
    assert undo["state"] == "completed" and undo["changed_blocks"] == changed, undo
    check_block(0, 110, 0, "orange_concrete_powder")
    check_block(1, 110, 0, "orange_wool")
    redone = inverse("worldedit_redo_operation", undo)
    assert redone["state"] == "completed" and redone["changed_blocks"] == changed, redone
    command("setblock 0 110 0 gold_block")
    rejected = inverse("worldedit_undo_operation", redone)
    assert rejected["state"] == "failed" and rejected["detail"] == "history_conflict" and rejected["changed_blocks"] == 0, rejected
    check_block(0, 110, 0, "gold_block")

    axial = [{"type": "set", "bounds": bounds([0, 111, 0], [1, 111, 1]),
              "pattern": block("oak_log", axis="x")}]
    applied = finished(execute(preview(axial)))
    assert applied["state"] == "completed" and applied["changed_blocks"] == 4, applied
    check_block(1, 111, 1, "oak_log[axis=x]")
    check_block(1, 111, 2, "air")
    axial[0]["pattern"] = block("oak_log", axis="wrong")
    mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=axial)
    axial[0]["pattern"] = block("command_block")
    mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=axial)
    axial[0]["pattern"] = block("stone")
    axial[0]["bounds"] = bounds([0, 112, 0], [64, 112, 0])
    mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=axial)
    axial[0]["bounds"] = bounds([0, 320, 0], [0, 320, 0])
    mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=axial)
    command("worldborder center 0 0")
    command("worldborder set 20")
    axial[0]["bounds"] = bounds([15, 112, 0], [15, 112, 0])
    mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=axial)
    command("worldborder set 59999968")
    command("setblock 3 111 2 chest")
    axial[0]["bounds"] = bounds([3, 111, 2], [3, 111, 2])
    skipped_tile = finished(execute(preview(axial)))
    assert skipped_tile["state"] == "completed" and skipped_tile["changed_blocks"] == 0, skipped_tile
    check_block(3, 111, 2, "chest")

    lengthy = [{"type": "set", "bounds": bounds([0, 112, 0], [31, 127, 15]), "pattern": block("stone")}]
    queued = execute(preview(lengthy))
    mcp.tool("worldedit_cancel_operation", operation_id=queued["operation_id"])
    stopped = finished(queued)
    assert stopped["state"] == "cancelled" and stopped["stop_requested"], stopped
    timed_out = finished(execute(preview(lengthy), timeout_ms=250))
    assert timed_out["timed_out"] and timed_out["quiesced"] and timed_out["changed_blocks"] < 8192, timed_out
    if timed_out["changed_blocks"] > 0:
        assert timed_out["history_available"], timed_out
        recovered = inverse("worldedit_undo_operation", timed_out)
        assert recovered["state"] == "completed" and recovered["changed_blocks"] == timed_out["changed_blocks"], recovered

    def set_step(a, b, pattern):
        return {"type": "set", "bounds": bounds(a, b), "pattern": pattern}

    command("fill 0 145 0 31 146 15 stone")
    command("setblock 0 146 0 air")
    mask_plan = [{"type": "replace", "bounds": bounds([0, 145, 0], [31, 146, 15]),
                  "mask": {"type": "all", "masks": [{"type": "y_range", "min_y": 146, "max_y": 146},
                            {"type": "existing"}, {"type": "simplex_threshold", "scale": 15, "seed": 7,
                                                  "min": -1000, "max": 0}]},
                  "pattern": block("yellow_wool")}]
    masked = finished(execute(preview(mask_plan)))
    assert masked["state"] == "completed" and 0 < masked["changed_blocks"] < 511, masked
    check_block(0, 145, 0, "stone")
    check_block(0, 146, 0, "air")
    command("setblock 0 147 0 stone")
    existing_mask = [{"type": "replace", "bounds": bounds([0, 147, 0], [1, 147, 0]),
                      "mask": {"type": "existing"}, "pattern": block("pink_wool")}]
    occupied = finished(execute(preview(existing_mask)))
    assert occupied["state"] == "completed" and occupied["changed_blocks"] == 1, occupied
    check_block(0, 147, 0, "pink_wool")
    check_block(1, 147, 0, "air")

    command("fill 0 133 0 2 133 0 stone")
    palette = [{"block": block(material)["block"], "weight": 1}
               for material in ("white_concrete", "white_wool")]
    transforms = [
        set_step([0, 130, 0], [2, 130, 0], {"type": "linear_2d", "entries": palette}),
        set_step([0, 131, 0], [2, 131, 0], {"type": "linear_3d", "entries": palette}),
        set_step([0, 130, 0], [2, 130, 0], {"type": "offset", "offset": [1, 0, 0], "pattern": {"type": "existing"}}),
        set_step([0, 132, 0], [1, 132, 0], {"type": "conditional",
                 "mask": {"type": "all", "masks": [{"type": "air"}, {"type": "not", "mask": {"type": "solid"}},
                         {"type": "any", "masks": [{"type": "air"}, {"type": "material", "materials": ["minecraft:stone"]}]}]},
                 "then": block("yellow_wool"), "else": block("orange_wool")}),
        {"type": "replace", "bounds": bounds([0, 133, 0], [3, 133, 0]), "mask": {"type": "surface"},
         "pattern": {"type": "surface_spread", "radius": 1, "seed": 1,
                     "pattern": {"type": "weighted", "seed": 2, "entries": [{"block": block("purple_wool")["block"], "weight": 1}]}}},
        set_step([0, 135, 0], [3, 137, 3], {"type": "spread", "radius": 1, "seed": 3, "pattern": block("black_wool")}),
    ]
    transformed = finished(execute(preview(transforms)))
    assert transformed["state"] == "completed" and 8 < transformed["changed_blocks"] < 72, transformed
    check_block(0, 130, 0, "white_wool")
    check_block(1, 130, 0, "white_concrete")
    check_block(2, 130, 0, "white_concrete")
    check_block(0, 131, 0, "white_wool")
    check_block(0, 132, 0, "yellow_wool")
    check_block(1, 133, 0, "stone")
    check_block(2, 133, 0, "purple_wool")
    check_block(3, 133, 0, "air")

    first = None
    for x in range(21):
        point = [x, 140, 0]
        result = finished(execute(preview([set_step(point, point, block("stone"))])))
        assert result["history_available"], result
        if first is None:
            first = result["operation_id"]
        if x == 19:
            assert mcp.tool(status_tool, operation_id=first)["history_available"]
    retired = mcp.tool(status_tool, operation_id=first)
    assert retired["state"] == "completed" and not retired["history_available"], retired
    print("disposable plan preview, exact placement, simplex, undo/redo and conflicts passed")

    copy = {"type": "copy", "bounds": bounds([0, 155, 0], [1, 155, 2])}
    command("setblock 0 155 0 oak_stairs[facing=east]")
    command("setblock 0 155 2 orange_wool")
    command("fill 10 155 2 12 155 3 red_wool")
    command("setblock 11 155 2 chest")
    command("setblock 13 155 3 gold_block")
    before_copy = mcp.tool("worldedit_get_context")["clipboards"]
    copy_plan = preview([copy])
    assert copy_plan["world_snapshot"] is False
    assert mcp.tool("worldedit_get_context")["clipboards"] == before_copy
    copied = finished(execute(copy_plan))
    assert copied["state"] == "completed" and copied["changed_blocks"] == 0 and not copied["history_available"], copied
    clip = copied["clipboard_id"]
    context = mcp.tool("worldedit_get_context")
    assert context["clipboards"][0]["dimensions"] == [2, 1, 3], context
    assert context["recent_operations"][0]["clipboard_id"] == clip, context
    original_seed = identity.read_bytes()
    try:
        identity.write_text(json.dumps({"seed": os.urandom(32).hex()}), encoding="utf-8")
        assert not mcp.tool("worldedit_get_context")["clipboards"]
        mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[
            {"type": "paste", "clipboard_id": clip, "destination": [10, 155, 2], "rotation": 90, "mirror": "x", "ignore_air": True}])
    finally:
        identity.write_bytes(original_seed)
    paste = {"type": "paste", "clipboard_id": clip, "destination": [10, 155, 2],
             "rotation": 90, "mirror": "x", "ignore_air": True}
    mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[copy, paste])
    pasted_plan = preview([paste])
    assert pasted_plan["bounds"] == bounds([10, 155, 2], [12, 155, 3]), pasted_plan
    assert pasted_plan["max_block_visits"] == 6, pasted_plan
    check_block(12, 155, 3, "red_wool")
    command("setblock 0 155 0 blue_wool")
    pasted = finished(execute(pasted_plan))
    assert pasted["state"] == "completed" and pasted["changed_blocks"] == 2, pasted
    check_block(12, 155, 3, "oak_stairs[facing=north]")
    check_block(10, 155, 3, "orange_wool")
    check_block(12, 155, 2, "red_wool")
    check_block(11, 155, 2, "chest")
    check_block(13, 155, 3, "gold_block")
    unpasted = inverse("worldedit_undo_operation", pasted)
    assert unpasted["changed_blocks"] == 2, unpasted
    check_block(12, 155, 3, "red_wool")
    repasted = inverse("worldedit_redo_operation", unpasted)
    assert repasted["changed_blocks"] == 2, repasted
    command("setblock 12 155 3 gold_block")
    conflict = inverse("worldedit_undo_operation", repasted)
    assert conflict["detail"] == "history_conflict" and conflict["changed_blocks"] == 0, conflict

    save_tool = "worldedit_save_schematic"
    load_tool = "worldedit_load_schematic"
    name = "fixture.schem"
    save_key = str(uuid4())
    params = {"epoch": epoch, "name": name, "clipboard_id": clip, "idempotency_key": save_key}
    saving = mcp.tool(save_tool, **params)
    assert mcp.tool(save_tool, **params)["operation_id"] == saving["operation_id"]
    saved = finished(saving)
    assert saved["state"] == "completed" and saved["publication_admitted"] and saved["schematic"] == name, saved
    saved_file = schematic_root / name
    original = saved_file.read_bytes()
    assert original.startswith(b"\x1f\x8b")
    listing = mcp.tool("worldedit_list_schematics")
    assert listing["items"] == [{"name": name, "bytes": len(original), "format": "sponge_v3_candidate"}], listing
    collision = finished(mcp.tool(save_tool, **{**params, "idempotency_key": str(uuid4())}))
    assert collision["state"] == "failed" and collision["detail"] == "schematic_already_exists", collision
    assert saved_file.read_bytes() == original
    loaded = finished(mcp.tool(load_tool, epoch=epoch, name=name, idempotency_key=str(uuid4())))
    assert loaded["state"] == "completed" and loaded["publication_admitted"] and loaded["schematic"] == name, loaded
    assert loaded["clipboard_id"] != clip, loaded
    assert next(item for item in mcp.tool("worldedit_get_context")["clipboards"]
                if item["clipboard_id"] == loaded["clipboard_id"])["dimensions"] == [2, 1, 3]
    command("fill 16 155 2 17 155 4 red_wool")
    command("setblock 17 155 2 chest")
    paste.update(clipboard_id=loaded["clipboard_id"], destination=[16, 155, 2], rotation=0, mirror="z", ignore_air=False)
    loaded_paste = finished(execute(preview([paste])))
    assert loaded_paste["state"] == "completed" and loaded_paste["changed_blocks"] == 5, loaded_paste
    check_block(16, 155, 4, "oak_stairs[facing=east]")
    check_block(16, 155, 2, "orange_wool")
    check_block(17, 155, 4, "air")
    check_block(17, 155, 2, "chest")
    loaded_undo = inverse("worldedit_undo_operation", loaded_paste)
    assert loaded_undo["changed_blocks"] == 5, loaded_undo
    check_block(17, 155, 4, "red_wool")
    (schematic_root / "broken.schem").write_bytes(b"not a schematic")
    rejected_file = finished(mcp.tool(load_tool, epoch=epoch, name="broken.schem", idempotency_key=str(uuid4())))
    assert rejected_file["state"] == "failed" and "clipboard_id" not in rejected_file, rejected_file
    mcp.tool(load_tool, error="worldedit_operation_epoch_unavailable", epoch=str(uuid4()), name=name,
             idempotency_key=str(uuid4()))
    if darwin_schematics:
        result = command("mcclaude-smoke-schematic")
        assert "McClaude native Sponge v3 interchange fixture ready" in result, result
        native_file = schematic_root / "editor.schem"
        assert native_file.is_file() and any(item["name"] == native_file.name
                                            for item in mcp.tool("worldedit_list_schematics")["items"])
        imported = finished(mcp.tool(load_tool, epoch=epoch, name=native_file.name, idempotency_key=str(uuid4())))
        assert imported["state"] == "completed" and imported["schematic"] == native_file.name, imported
        assert next(item for item in mcp.tool("worldedit_get_context")["clipboards"]
                    if item["clipboard_id"] == imported["clipboard_id"])["dimensions"] == [3, 1, 1]
        command("fill 20 155 2 22 155 2 red_wool")
        native_paste = {**paste, "clipboard_id": imported["clipboard_id"], "destination": [20, 155, 2], "mirror": "none"}
        imported_paste = finished(execute(preview([native_paste])))
        assert imported_paste["state"] == "completed" and imported_paste["changed_blocks"] == 3, imported_paste
        check_block(20, 155, 2, "lime_wool")
        check_block(21, 155, 2, "air")
        check_block(22, 155, 2, "oak_stairs[facing=west]")

        invalid = mcp.collect(mcp.send_tool(load_tool, epoch=epoch, name="../fixture.schem", idempotency_key=str(uuid4())))
        assert next(iter(invalid.values()))["isError"], invalid
        outside = schematic_root.parent / "outside.schem"
        outside.write_bytes(original)
        (schematic_root / "linked.schem").symlink_to(outside)
        os.link(outside, schematic_root / "hardlink.schem")
        (schematic_root / "directory.schem").mkdir()
        names = {item["name"] for item in mcp.tool("worldedit_list_schematics")["items"]}
        for unsafe in ("linked.schem", "hardlink.schem", "directory.schem"):
            assert unsafe not in names, names
            refusal = finished(mcp.tool(load_tool, epoch=epoch, name=unsafe, idempotency_key=str(uuid4())))
            assert refusal["state"] == "failed" and "clipboard_id" not in refusal, refusal
        assert outside.read_bytes() == original

        pending = mcp.tool(save_tool, **{**params, "name": "race.schem", "idempotency_key": str(uuid4())})
        mcp.tool("worldedit_cancel_operation", operation_id=pending["operation_id"])
        raced = finished(pending)
        destination = schematic_root / "race.schem"
        if raced["publication_admitted"]:
            assert raced["state"] == "completed" and raced["schematic"] == "race.schem", raced
            assert destination.read_bytes() == original
        else:
            assert raced["state"] == "cancelled" and "schematic" not in raced and not destination.exists(), raced
        print(f"production Darwin native interchange, type/path refusal and signed cancellation race ({raced['state']}) passed")
    too_big_copy = [{"type": "copy", "bounds": bounds([0, 170, 0], [31, 185, 15])}]
    before_abort = {item["clipboard_id"] for item in mcp.tool("worldedit_get_context")["clipboards"]}
    cancelled_copy = execute(preview(too_big_copy))
    mcp.tool("worldedit_cancel_operation", operation_id=cancelled_copy["operation_id"])
    stopped_copy = finished(cancelled_copy)
    assert stopped_copy["state"] == "cancelled" and "clipboard_id" not in stopped_copy, stopped_copy
    timed_copy = finished(execute(preview(too_big_copy), timeout_ms=250))
    assert timed_copy["timed_out"] and "clipboard_id" not in timed_copy, timed_copy
    assert {item["clipboard_id"] for item in mcp.tool("worldedit_get_context")["clipboards"]} == before_abort
    assert not list(schematic_root.glob("*.tmp"))
    print("disposable clipboard and configured Sponge v3 schematic round trip passed")
    if geometry:
        def place(a, b, material, **properties):
            return {"type": "set", "bounds": bounds(a, b), "pattern": block(material, **properties)}

        def shape(node, material, fill="solid"):
            return {"type": "shape", "fill": fill, "shape": node, "pattern": block(material)}

        def door(p):
            return {"type": "door", "base": p, "block": block("oak_door", facing="east", hinge="right")["block"]}

        command("setblock 16 202 8 gold_block")
        base = [
            shape({"type": "floor", "bounds": bounds([4, 199, 3], [9, 201, 7])}, "stone"),
            shape({"type": "sphere", "center": [14, 202, 8], "radius": 1}, "orange_wool", "shell"),
            door([5, 200, 4]),
            {"type": "repeat", "clipboard_id": clip, "destination": [8, 205, 4], "rotation": 0, "mirror": "none",
             "ignore_air": False, "count": 2, "stride": [0, 0, 2], "alternate_mirror": "x"},
        ]
        drafted = mcp.tool(preview_tool, world_id=world_id, seed=37, steps=base)
        assert drafted["bounds"] == bounds([4, 199, 3], [15, 205, 9]), drafted
        assert drafted["chunk_count"] == 1 and drafted["max_write_attempts"] == 50, drafted
        assert len(drafted["steps"]) == 5 and not drafted["world_snapshot"], drafted
        check_block(5, 199, 4, "air")
        key = str(uuid4())
        first = mcp.tool(start_tool, plan_id=drafted["plan_id"], idempotency_key=key)
        assert first["operation_id"] == mcp.tool(start_tool, plan_id=drafted["plan_id"], idempotency_key=key)["operation_id"]
        build = finished(first)
        assert build["state"] == "completed" and build["steps_completed"] == build["steps_total"] == 5, build
        for x, y, z, state in (
            (5, 199, 4, "stone"), (5, 200, 4, "oak_door[facing=east,half=lower,hinge=right]"),
            (5, 201, 4, "oak_door[facing=east,half=upper,hinge=right]"),
            (14, 202, 8, "air"), (14, 203, 8, "orange_wool"), (16, 202, 8, "gold_block"),
            (8, 205, 4, "oak_stairs[facing=east]"), (9, 205, 6, "oak_stairs[facing=west]"),
            (8, 205, 6, "air"), (9, 205, 8, "orange_wool"), (9, 205, 9, "air"),
        ):
            check_block(x, y, z, state)
        undo = inverse("worldedit_undo_operation", build)
        assert undo["state"] == "completed" and undo["changed_blocks"] == build["changed_blocks"], undo
        check_block(5, 201, 4, "air")
        check_block(9, 205, 6, "air")
        redo = inverse("worldedit_redo_operation", undo)
        assert redo["state"] == "completed" and redo["changed_blocks"] == build["changed_blocks"], redo
        check_block(5, 200, 4, "oak_door[facing=east,half=lower]")

        command("setblock 4 210 5 oak_fence")
        network = [
            place([5, 210, 5], [7, 210, 5], "oak_fence"),
            place([6, 210, 4], [6, 210, 6], "oak_fence"),
            place([10, 210, 5], [12, 210, 5], "glass_pane"),
            place([5, 210, 9], [7, 210, 9], "cobblestone_wall"),
            place([8, 210, 9], [8, 210, 9], "oak_fence_gate", facing="north"),
            place([10, 210, 9], [10, 210, 9], "oak_stairs", facing="north"),
            place([10, 210, 8], [10, 210, 8], "oak_stairs", facing="west"),
            {"type": "connect", "bounds": bounds([5, 210, 4], [13, 210, 10]),
             "families": ["stairs", "fences", "panes", "walls", "gates"]},
        ]
        draft_network = preview(network)
        assert draft_network["bounds"] == bounds([4, 210, 3], [14, 210, 11]), draft_network
        assert draft_network["read_bounds"] == bounds([3, 210, 2], [15, 211, 12]), draft_network
        check_block(4, 210, 5, "oak_fence[east=false]")
        connected = finished(execute(draft_network))
        assert connected["state"] == "completed" and connected["steps_completed"] == 8, connected
        check_block(6, 210, 5, "oak_fence[north=true,east=true,south=true,west=true]")
        check_block(4, 210, 5, "oak_fence[east=true]")
        check_block(11, 210, 5, "glass_pane[east=true,west=true,north=false,south=false]")
        check_block(6, 210, 9, "cobblestone_wall[east=low,west=low,up=false]")
        check_block(8, 210, 9, "oak_fence_gate[in_wall=true,facing=north]")
        check_block(10, 210, 9, "oak_stairs[facing=north,shape=outer_left]")
        check_block(3, 210, 5, "air")
        disconnected = inverse("worldedit_undo_operation", connected)
        assert disconnected["state"] == "completed" and disconnected["changed_blocks"] == connected["changed_blocks"], disconnected
        check_block(4, 210, 5, "oak_fence[east=false]")
        reconnected = inverse("worldedit_redo_operation", disconnected)
        check_block(4, 210, 5, "oak_fence[east=true]")
        command("setblock 4 210 5 red_wool")
        disputed = inverse("worldedit_undo_operation", reconnected)
        assert disputed["detail"] == "history_conflict" and disputed["changed_blocks"] == 0, disputed
        check_block(6, 210, 5, "oak_fence[north=true]")

        command("setblock 5 216 4 gold_block")
        partial_plan = preview([place([5, 214, 4], [5, 214, 4], "stone"), door([5, 215, 4])])
        partial = finished(execute(partial_plan))
        assert partial["state"] == "failed" and partial["detail"] == "door_precondition_failed", partial
        assert partial["steps_completed"] == 1 and partial["changed_blocks"] == 1 and partial["history_available"], partial
        check_block(5, 215, 4, "air")
        check_block(5, 216, 4, "gold_block")
        assert inverse("worldedit_undo_operation", partial)["changed_blocks"] == 1
        check_block(5, 214, 4, "air")
        mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[
            shape({"type": "sphere", "center": [12, 200, 8], "radius": 30}, "stone")])
        envelope = mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[
            {**base[-1], "count": 3, "stride": [127, 0, 0]}])
        assert "at most 128 blocks per axis" in envelope["error"]["message"], envelope
        tile = shape({"type": "cuboid", "bounds": bounds([0, 228, 0], [31, 259, 15])}, "stone")
        mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[
            tile, tile, shape({"type": "cuboid", "bounds": bounds([0, 228, 0], [0, 228, 0])}, "stone")])
        print("bounded geometry, mirrored overlap, connectivity halo, paired doors and scoped history passed")
    if terrain:
        command("forceload add 0 0 47 31")
        command("setblock 0 245 3 gold_block")
        command("setblock 2 239 4 chest")
        command("setblock 3 244 4 chest")
        command("setblock 37 241 4 gold_block")
        area = bounds([0, 238, 3], [36, 246, 7])
        analyze_tool = "worldedit_analyze_region"

        def analyze(spacing=1, region=area):
            return mcp.tool(analyze_tool, world_id=world_id, bounds=region, spacing=spacing)

        def layer(depth, low_slope, material):
            return {"depth": depth, "height": [238, 246], "slope": [low_slope, 63], "pattern": block(material)}

        step = {
            "type": "terrain", "bounds": area, "mode": "raise",
            "noise": {"seed": 77, "scale": 8, "base_height": 241, "amplitude": 5, "octaves": 3,
                      "persistence_milli": 500, "lacunarity_milli": 2000, "falloff": 2, "smooth": 1,
                      "profile": "ridge"},
            "foundation": block("stone"),
            "layers": [layer([0, 0], 1, "orange_wool"), layer([0, 0], 0, "grass_block"),
                       layer([0, 0], 0, "red_wool"), layer([1, 1], 0, "dirt")],
        }
        before = analyze()
        assert before["dimensions_xz"] == [37, 5] and before["sampled_columns"] == 185, before
        assert before["heightmap"][0] == 245 and before["heightmap"].count(None) == 182, before
        assert before["surface_material_histogram"] == {"minecraft:chest": 2, "minecraft:gold_block": 1}, before
        assert before["surface"]["outside_building_materials_columns"] == 3, before
        sparse = analyze(3)
        assert sparse["dimensions_xz"] == [13, 2] and sparse["sparse_sampling"] and not sparse["world_snapshot"], sparse
        assert sparse["block_reads"] <= sparse["max_block_reads"], sparse
        mcp.tool(analyze_tool, error="worldedit_analysis_invalid", world_id=world_id,
                 bounds=bounds([0, 238, 0], [32, 246, 31]), spacing=1)
        mcp.tool(analyze_tool, error="worldedit_analysis_invalid", world_id=world_id,
                 bounds=bounds([400000, 238, 400000], [400001, 246, 400001]), spacing=1)

        plan = preview([step])
        assert plan["bounds"] == plan["read_bounds"] == area and plan["chunk_count"] == 3, plan
        assert len(plan["steps"]) == 2 and plan["max_snapshot_reads"] == 1665 and plan["undo_if_verified"], plan
        assert analyze()["heightmap"] == before["heightmap"]
        key = str(uuid4())
        started = mcp.tool(start_tool, plan_id=plan["plan_id"], idempotency_key=key)
        retry = mcp.tool(start_tool, plan_id=plan["plan_id"], idempotency_key=key)
        assert started["operation_id"] == retry["operation_id"]
        generated = finished(retry)
        assert generated["state"] == "completed" and generated["steps_completed"] == 2 and generated["history_available"], generated
        after = analyze()
        assert after["surface"]["air_only_columns"] == 0 and after["surface"]["min_y"] == 241, after
        assert after["surface_material_histogram"].get("minecraft:orange_wool", 0) > 0, after
        assert after["surface_material_histogram"].get("minecraft:grass_block", 0) > 0, after
        assert "minecraft:red_wool" not in after["surface_material_histogram"], after
        for x, y, z, state in ((36, 238, 7, "stone"), (36, 240, 7, "dirt"), (36, 241, 7, "grass_block"),
                                (36, 242, 7, "air"), (0, 245, 3, "gold_block"), (37, 241, 4, "gold_block"),
                                (2, 239, 4, "chest"), (3, 244, 4, "chest")):
            check_block(x, y, z, state)
        undone = inverse("worldedit_undo_operation", generated)
        assert undone["state"] == "completed" and undone["changed_blocks"] == generated["changed_blocks"], undone
        assert analyze()["heightmap"] == before["heightmap"]
        redone = inverse("worldedit_redo_operation", undone)
        assert redone["state"] == "completed" and analyze()["heightmap"] == after["heightmap"], redone
        command("setblock 36 238 7 red_wool")
        disputed = inverse("worldedit_undo_operation", redone)
        assert disputed["detail"] == "history_conflict" and disputed["changed_blocks"] == 0, disputed

        carve = {**step, "mode": "carve", "noise": {**step["noise"], "amplitude": 0},
                 "mask": {"type": "material", "materials": ["minecraft:gold_block", "minecraft:chest"]}}
        cut = finished(execute(preview([carve])))
        assert cut["state"] == "completed" and cut["changed_blocks"] == 1, cut
        check_block(0, 245, 3, "air")
        check_block(3, 244, 4, "chest")
        check_block(36, 240, 7, "dirt")

        mixed_area = bounds([34, 239, 5], [36, 243, 6])
        command("setblock 36 243 6 gold_block")
        command("setblock 34 240 6 chest")
        mixed_before = analyze(region=mixed_area)
        cut_and_fill = {**step, "bounds": mixed_area, "mode": "cut_and_fill",
                        "noise": {**step["noise"], "amplitude": 0}, "foundation": block("deepslate"), "layers": []}
        reshaped = finished(execute(preview([cut_and_fill])))
        assert reshaped["state"] == "completed" and reshaped["history_available"], reshaped
        check_block(36, 243, 6, "air")
        check_block(36, 241, 6, "deepslate")
        check_block(34, 240, 6, "chest")
        restored = inverse("worldedit_undo_operation", reshaped)
        assert restored["changed_blocks"] == reshaped["changed_blocks"], restored
        assert analyze(region=mixed_area)["heightmap"] == mixed_before["heightmap"]
        check_block(36, 243, 6, "gold_block")

        large = {**step, "bounds": bounds([0, 220, 0], [31, 252, 31])}
        draft = preview([large])
        assert draft["max_block_visits"] == 33792 and draft["max_snapshot_reads"] == 33792, draft
        cancelled = execute(draft)
        mcp.tool("worldedit_cancel_operation", operation_id=cancelled["operation_id"])
        stopped = finished(cancelled)
        assert stopped["state"] == "cancelled" and stopped["changed_blocks"] == 0, stopped
        queued = mcp.tool("get_server_capabilities")["features"]["worldedit"]["terrain"]["async_queue"]
        wider = {**large, "bounds": bounds([0, 210, 0], [47, 252, 31])}
        if queued:
            assert preview([wider])["max_block_visits"] == 66048
            assert preview([large, large])["max_block_visits"] == 67584
        else:
            mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[wider])
            mcp.tool(preview_tool, error="worldedit_plan_invalid", world_id=world_id, steps=[large, large])
        print("signed analysis, tiled terrain, protected tiles, layer priority, grouped undo/redo and explicit carve passed")
    return preview(too_big_copy)["plan_id"]


def check_analysis_abort(mcp, world_id, relay_log):
    tool = "worldedit_analyze_region"
    mcp.call("tools/call", {"name": "send_command",
                           "arguments": {"server": mcp.server, "command": "forceload add 64 0 79 15"}})
    small = {"world_id": world_id, "bounds": {"min": [64, 120, 0], "max": [64, 120, 0]}, "spacing": 1}
    assert mcp.tool(tool, **small)["heightmap"] == [None]

    def forwarded():
        return relay_log.read_text(encoding="utf-8").count("RPC request:")

    previous = forwarded()
    request = mcp.send_tool(tool, world_id=world_id, bounds={"min": [64, 120, 0], "max": [79, 247, 15]}, spacing=1)
    wait_for(lambda: forwarded() > previous, "long signed analysis forwarded", timeout=2)
    mcp.tool(tool, error="worldedit_analysis_busy", **small)
    began = time.monotonic()
    mcp.send("notifications/cancelled", {"requestId": request, "reason": "disposable analysis abort"}, notification=True)

    def replacement():
        result = mcp.call("tools/call", {"name": tool, "arguments": {"server": mcp.server, **small}})
        data = result["structuredContent"]
        if result.get("isError"):
            assert data["error"]["code"] == "worldedit_analysis_busy", data
            return None
        return data

    resumed = wait_for(replacement, "fresh signed analysis after abort", timeout=2)
    assert resumed["heightmap"] == [None] and resumed["block_reads"] == 1, resumed
    print(f"signed MCP analysis abort released the disposable read slot in {time.monotonic() - began:.3f}s")


def check_private_capture(mcp, world_id, web_port, identity, work, env):
    def command(text):
        response = mcp.call("tools/call", {"name": "send_command", "arguments": {"server": mcp.server, "command": text}})
        assert not response.get("isError"), response

    command("forceload add -64 -64 63 63")
    command("fill -35 70 -25 -3 70 25 red_concrete")
    command("fill 3 71 -25 35 71 25 blue_concrete")
    command("fill -30 71 -15 -10 78 15 orange_wool")
    command("save-all flush")

    def tile_ready(path):
        connection = http.client.HTTPConnection("127.0.0.1", web_port, timeout=1)
        try:
            connection.request("GET", path)
            reply = connection.getresponse()
            return reply.status == 200 and bool(reply.read(1))
        except OSError:
            return False
        finally:
            connection.close()

    wait_for(lambda: tile_ready("/maps/world/tiles/0/x-1/z-1.prbm")
             and tile_ready("/maps/world/tiles/0/x0/z-1.prbm"), "natural BlueMap fixture tile updates", timeout=180)
    camera = {"kind": "camera", "world_id": world_id, "focus": [-16, 73, 0], "distance": 45, "yaw": 0, "pitch": 65}
    mcp.tool("capture_world_view", error="bluemap_map_unavailable", view=camera, map_id="missing", width=320, height=256)
    mcp.tool("capture_world_view", error="bluemap_view_invalid", view={**camera, "focus": [-16, 2000, 0]})

    def capture(view, name):
        reply = mcp.call("tools/call", {"name": "capture_world_view", "arguments": {
            "server": mcp.server, "view": view, "width": 320, "height": 256}})
        assert not reply.get("isError"), reply
        data = reply["structuredContent"]
        image, = [entry for entry in reply["content"] if entry["type"] == "image"]
        png = base64.b64decode(image["data"], validate=True)
        assert image["mimeType"] == "image/png" and png.startswith(b"\x89PNG\r\n\x1a\n"), data
        assert int.from_bytes(png[16:20], "big") == 320 and int.from_bytes(png[20:24], "big") == 256
        assert data["map_id"] == "world" and data["world_id"] == world_id, data
        assert data["freshness"]["status"] == "unknown" and data["freshness"]["includes_referenced_edit"] is None, data
        assert data["coverage"]["loaded_high_resolution_tiles"] > 0 and data["coverage"]["center_hit"], data
        (work / f"{name}.png").write_bytes(png)
        return data, hashlib.sha256(png).hexdigest()

    left, first_image = capture(camera, "west-view")
    right, second_image = capture({**camera, "focus": [16, 71, 0]}, "east-view")
    assert left["coverage"]["center_hit"][0] < 0 < right["coverage"]["center_hit"][0]
    assert first_image != second_image
    ready = mcp.tool("get_server_capabilities")["features"]["rendering"]
    assert ready["private_renderer"]["available"], ready

    region = {"min": [-20, 71, 0], "max": [-16, 72, 4]}
    preview = mcp.tool("worldedit_preview_plan", world_id=world_id, steps=[
        {"type": "set", "bounds": region, "pattern": {"type": "block", "block": {"id": "minecraft:lime_wool"}}}])
    start = mcp.tool("worldedit_execute_plan", plan_id=preview["plan_id"], idempotency_key=str(uuid4()))
    operation = {"kind": "operation", "operation_id": start["operation_id"]}

    def settled():
        status = mcp.tool("worldedit_operation_status", operation_id=start["operation_id"])
        return status if status["quiesced"] else None

    assert wait_for(settled, "bounded view reference edit")["history_available"]
    original = identity.read_bytes()
    try:
        identity.write_text(json.dumps({"seed": os.urandom(32).hex()}), encoding="utf-8")
        mcp.tool("capture_world_view", error="bluemap_operation_unavailable", view=operation)
    finally:
        identity.write_bytes(original)
    framed, _ = capture(operation, "retained-operation-view")
    assert framed["coverage"]["framed_change_bounds"] == region, framed
    print(f"Private BlueMap PNGs from distinct cameras passed ({first_image}, {second_image}); freshness remains unknown")
    check_provider_abort(mcp.server, camera, work, env)


def check_provider_abort(server_id, camera, work, env):
    received, released = Queue(), Queue()

    class StalledProvider(BaseHTTPRequestHandler):
        def do_GET(self):
            received.put(self.path)
            self.connection.settimeout(22)
            try:
                if self.connection.recv(1) == b"":
                    released.put(True)
            except ConnectionResetError:
                released.put(True)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), StalledProvider) as fixture, (work / "stalled-mcp.log").open("w") as log:
        thread = Thread(target=fixture.serve_forever, daemon=True)
        thread.start()
        env = {**env, "MCCLAUDE_BLUEMAP_ORIGIN": f"http://127.0.0.1:{fixture.server_port}"}
        process = subprocess.Popen(["node", str(ROOT / "mcp-server/dist/index.js")], cwd=work, env=env,
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log, text=True, **WINDOWLESS)
        try:
            stalled = Mcp(process)
            stalled.server = server_id
            request = stalled.send_tool("capture_world_view", view=camera)
            assert received.get(timeout=5) == "/settings.json"
            stalled.send("notifications/cancelled", {"requestId": request, "reason": "disposable provider abort"},
                         notification=True)
            assert released.get(timeout=3)
            stalled.tool("capture_world_view", error="bluemap_capture_timeout", view=camera)
            assert received.get(timeout=1) == "/settings.json"
            assert released.get(timeout=2)
            stalled.send_tool("capture_world_view", view=camera)
            assert received.get(timeout=5) == "/settings.json"
            process.stdin.close()
            assert released.get(timeout=3)
            assert process.wait(timeout=5) == 0
            print("Signed capture cancellation, timeout and MCP EOF closed stalled private provider connections")
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
            fixture.shutdown()
            thread.join(timeout=3)


def run_case(name, server_jar, extra_jars, legacy_plugin=None, darwin_quarantine=False, darwin_schematics=False,
             geometry=False, terrain=False, analysis_abort=False, capture=False, bluemap_client=None):
    work = Path(tempfile.mkdtemp(prefix=f"mcclaude-we-{name}-"))
    server = work / "server"
    server.mkdir()
    port, relay_port = free_port(), free_port()
    if name == "bluemap":
        web_port = free_port()
        write(server / "plugins/BlueMap/webserver.conf",
              f'enabled: {str(capture).lower()}\nip: "127.0.0.1"\nport: {web_port}\n')
        write(server / "plugins/BlueMap/core.conf", "accept-download: true\nrender-thread-count: 1\n")
        if bluemap_client:
            cache = server / "bluemap/minecraft-client-26.3.jar"
            cache.parent.mkdir()
            shutil.copyfile(bluemap_client, cache)
    token = "disposable-" + os.urandom(24).hex()
    write(server / "eula.txt", "eula=true\n")
    write(server / "server.properties", f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\n"
          "level-type=minecraft:flat\nlevel-seed=42\nview-distance=3\nsimulation-distance=3\n")
    write(server / "plugins/McClaude/config.yml", f"server-url: ws://127.0.0.1:{relay_port}/ws/plugin\n"
          f"server-token: '{token}'\nserver-name: disposable-{name}\n"
          "allowed-paths: ['']\nblocked-files: []\nblocked-commands: []\n")
    shutil.copyfile(legacy_plugin or ROOT / "minecraft-plugin/build/libs/McClaude.jar", server / "plugins/McClaude.jar")
    for jar in extra_jars:
        shutil.copyfile(jar, server / "plugins" / jar.name)
    if darwin_schematics:
        probe = ROOT / "minecraft-plugin/build/libs/WorldEditSmokeHooks.jar"
        shutil.copyfile(probe, server / "plugins" / probe.name)
    schematic_root = work / "configured-schematic-folder"
    if name in {"fawe", "worldedit"}:
        schematic_root.mkdir()
        vendor, config, resource = (("FastAsyncWorldEdit", "worldedit-config.yml", "defaults/worldedit-config.yml")
                                    if name == "fawe" else ("WorldEdit", "config.yml", "defaults/config.yml"))
        with ZipFile(extra_jars[0]) as jar:
            config_text = jar.read(resource).decode("utf-8").replace("dir: schematics", f"dir: {json.dumps(schematic_root.as_posix())}")
        write(server / "plugins" / vendor / config, config_text)
    identity = work / "identity.json"
    with os.fdopen(os.open(identity, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
        json.dump({"seed": os.urandom(32).hex()}, stream)
    env = {**os.environ, "PORT": str(relay_port), "MCCLAUDE_URL": f"http://127.0.0.1:{relay_port}",
           "MCCLAUDE_TOKEN": token, "MCCLAUDE_OPERATION_IDENTITY_FILE": str(identity)}
    if analysis_abort:
        env["LOG_LEVEL"] = "2"
    if capture:
        env["MCCLAUDE_BLUEMAP_SERVER"] = str(uuid5(NAMESPACE_DNS, hashlib.sha256(token.encode()).hexdigest() + ":disposable-" + name))
        env["MCCLAUDE_BLUEMAP_ORIGIN"] = f"http://127.0.0.1:{web_port}"
    with ((work / "relay.log").open("w") as relay_log,
          (work / "server.log").open("w") as server_log,
          (work / "mcp.log").open("w") as mcp_log):
        relay = subprocess.Popen(["node", str(ROOT / "intermediate-server/dist/index.js")],
                                 cwd=work, env=env, stdout=relay_log, stderr=subprocess.STDOUT, **WINDOWLESS)
        minecraft = subprocess.Popen(["java", "-Xms512M", "-Xmx1500M", "-Dterminal.ansi=false",
                                      "-Dterminal.jline=false", "-jar", str(server_jar.resolve()), "nogui"],
                                     cwd=server, env=env, stdin=subprocess.PIPE, stdout=server_log,
                                     stderr=subprocess.STDOUT, text=True, **WINDOWLESS)
        mcp_process = subprocess.Popen(["node", str(ROOT / "mcp-server/dist/index.js")],
                                       cwd=work, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       stderr=mcp_log, text=True, **WINDOWLESS)
        try:
            mcp = Mcp(mcp_process)
            def online():
                try:
                    result = mcp.call("tools/call", {"name": "list_servers", "arguments": {}})
                    servers = json.loads(result["content"][0]["text"])["servers"]
                    return next((s["id"] for s in servers if s["name"] == f"disposable-{name}" and s["online"]), None)
                except Exception:
                    return None
            mcp.server = wait_for(online, f"{name} server online", timeout=130)
            if legacy_plugin:
                assert "skript" in mcp.tool("get_server_capabilities")
                for operation in ("worldedit_operation_status", "worldedit_cancel_operation"):
                    mcp.tool(operation, error="worldedit_capability_unavailable", operation_id=f"{uuid4()}.{uuid4()}")
                for operation in ("worldedit_get_context", "worldedit_list_schematics"):
                    mcp.tool(operation, error="worldedit_capability_unavailable")
                mcp.tool("worldedit_analyze_region", error="worldedit_capability_unavailable", world_id=str(uuid4()),
                         bounds={"min": [0, 100, 0], "max": [1, 100, 1]}, spacing=1)
                mcp.tool("worldedit_execute_plan", error="worldedit_capability_unavailable",
                         plan_id=f"{uuid4()}.{uuid4()}", idempotency_key=str(uuid4()))
                mcp.tool("capture_world_view", error="bluemap_capture_unavailable",
                         view={"kind": "camera", "world_id": str(uuid4()), "focus": [0, 70, 0],
                               "distance": 32, "yaw": 0, "pitch": 65})
                print("legacy plugin: existing capabilities work and operation tools report unavailable")
                return

            def read_inventory(previous=None):
                try:
                    result = mcp.tool("get_server_capabilities")
                except AssertionError:
                    return None  # The relay can be reconnecting during a config reload.
                stamp = result["features"]["worldedit"]["inventory_refreshed_at"]
                return result if stamp and stamp != previous else None

            capabilities = wait_for(read_inventory, "jar inventory refresh")
            we = capabilities["features"]["worldedit"]
            expected = {"none": ("worldedit_not_installed", None),
                        "fawe": (None, "fawe"), "worldedit": (None, "worldedit"),
                        "both": ("worldedit_conflicting_plugins", None),
                        "bluemap": ("worldedit_not_installed", None)}[name]
            assert (we["unavailable_reason"], we["implementation"]) == ((None, "fawe") if capture else expected), we
            assert capabilities["schema_version"] == 2, capabilities
            assert we["operation_registry"]["identity_protocol"] == 1
            assert we["resource_limits"]["max_axis"] == 64
            assert we["history"]["max_records"] == 20
            assert we["history"]["retention_seconds"] == 1800
            assert we["operation_registry"]["retention_seconds"] == 900
            assert we["operation_registry"]["start_available"] == (name in {"fawe", "worldedit"} or capture)
            epoch = we["operation_registry"]["epoch"]
            unregistered = f"{epoch}.{uuid4()}"
            mcp.tool("worldedit_operation_status", error="worldedit_operation_not_found", operation_id=unregistered)
            unavailable = f"{uuid4()}.{uuid4()}"
            for operation in ("worldedit_operation_status", "worldedit_cancel_operation"):
                result = mcp.tool(operation, error="worldedit_operation_epoch_unavailable", operation_id=unavailable)
                assert "request_nonce" not in result, result
            if name == "bluemap":
                assert capabilities["features"]["rendering"]["detected"], capabilities["features"]["rendering"]

                def rendering_ready():
                    rendering = mcp.tool("get_server_capabilities")["features"]["rendering"]
                    return rendering if rendering["api_health"] == "ready" else None

                rendering = wait_for(rendering_ready, "BlueMap API readiness", timeout=130)
                assert rendering["detected"] and rendering["api_available"], rendering
                assert not rendering["private_renderer"]["available"], rendering
                if capture:
                    world = next(item["id"] for item in we["loaded_worlds"] if item["name"] == "world")
                    check_private_capture(mcp, world, web_port, identity, work, env)
                    minecraft.stdin.write("mcclaude reload\n")
                    minecraft.stdin.flush()
                    assert wait_for(lambda: read_inventory(we["inventory_refreshed_at"]),
                                    "capture server reconnect and inventory refresh", timeout=30)["features"]["rendering"]["api_available"]
                    after = mcp.tool("capture_world_view", view={"kind": "camera", "world_id": world,
                                     "focus": [-16, 73, 0], "distance": 45, "yaw": 0, "pitch": 65},
                                     width=320, height=256)
                    assert after["freshness"]["status"] == "unknown"
                    print("Private capture succeeded after McClaude reload")
                    return
                with socket.socket() as sock:
                    assert sock.connect_ex(("127.0.0.1", web_port)) != 0, "BlueMap webserver opened its test port"
                mcp.tool("capture_world_view", error="bluemap_private_provider_not_configured",
                         view={"kind": "camera", "world_id": next(item["id"] for item in we["loaded_worlds"] if item["name"] == "world"),
                               "focus": [0, 70, 0], "distance": 32, "yaw": 0, "pitch": 65})
                print(f"BlueMap {rendering['version']}, API {rendering['api_version']} ready with webserver disabled")
            else:
                assert capabilities["features"]["rendering"]["unavailable_reason"] == "bluemap_not_installed"
                mcp.tool("capture_world_view", error="bluemap_not_installed",
                         view={"kind": "camera", "world_id": next(item["id"] for item in we["loaded_worlds"] if item["name"] == "world"),
                               "focus": [0, 70, 0], "distance": 32, "yaw": 0, "pitch": 65})
            if name in {"fawe", "worldedit"}:
                if darwin_quarantine:
                    for tool in ("worldedit_list_schematics", "worldedit_load_schematic", "worldedit_save_schematic"):
                        assert we["per_tool"][tool]["unavailable_reason"] == "worldedit_schematic_darwin_unverified", we
                        assert not we["per_tool"][tool]["available"], we
                    mcp.tool("worldedit_list_schematics", error="worldedit_schematic_darwin_unverified")
                    print(f"{name}: production Darwin schematic quarantine verified")
                    return
                world_id = next(item["id"] for item in we["loaded_worlds"] if item["name"] == "world")
                previous_plan = check_plans(mcp, world_id, identity, schematic_root, epoch, darwin_schematics, geometry, terrain)
                if name == "worldedit" or darwin_schematics:
                    names = ("worldedit_list_schematics", "worldedit_load_schematic", "worldedit_save_schematic")

                    def schematic_status(expected):
                        status = mcp.tool("get_server_capabilities")["features"]["worldedit"]["per_tool"]
                        if all(status[tool]["unavailable_reason"] == expected for tool in names):
                            return status

                    wait_for(lambda: schematic_status(None), "fresh usable root capability", timeout=15)
                    if darwin_schematics:
                        assert schematic_root.stat().st_dev == work.stat().st_dev
                        caps = mcp.tool("get_server_capabilities")["features"]["worldedit"]["schematics"]
                        assert caps["darwin_verified"], caps
                        assert caps["root_read_unavailable_reason"] is None and caps["root_write_unavailable_reason"] is None, caps
                        # The root can remain readable while save is unavailable.
                        schematic_root.chmod(0o500)
                        try:
                            assert mcp.tool("worldedit_list_schematics")["items"]
                            caps = mcp.tool("get_server_capabilities")["features"]["worldedit"]
                            assert caps["schematics"]["root_read_unavailable_reason"] is None, caps
                            assert caps["schematics"]["root_write_unavailable_reason"] == "worldedit_schematic_root_not_writable", caps
                            assert caps["per_tool"]["worldedit_load_schematic"]["available"], caps
                            assert not caps["per_tool"]["worldedit_save_schematic"]["available"], caps
                            clip = mcp.tool("worldedit_get_context")["clipboards"][0]["clipboard_id"]
                            started = mcp.tool("worldedit_save_schematic", epoch=epoch, name="denied.schem",
                                               clipboard_id=clip, idempotency_key=str(uuid4()))

                            def settled_denial():
                                operation = mcp.tool("worldedit_operation_status", operation_id=started["operation_id"])
                                return operation if operation["quiesced"] else None

                            denied = wait_for(settled_denial, "denied save", timeout=15)
                            assert denied["state"] == "failed" and denied["detail"] == "worldedit_schematic_root_not_writable", denied
                            assert not (schematic_root / "denied.schem").exists()
                        finally:
                            schematic_root.chmod(0o700)
                    moved_root = schematic_root.with_name("moved-schematic-folder")
                    schematic_root.rename(moved_root)
                    mcp.tool("worldedit_list_schematics", error="worldedit_schematic_root_missing")
                    missing = wait_for(lambda: schematic_status("worldedit_schematic_root_missing"),
                                       "root capability after removal", timeout=15)
                    assert all(not missing[tool]["available"] for tool in names)
                    if darwin_schematics:
                        schematic_root.symlink_to(moved_root, target_is_directory=True)
                        try:
                            mcp.tool("worldedit_list_schematics", error="worldedit_schematic_root_inaccessible")
                            wait_for(lambda: schematic_status("worldedit_schematic_root_inaccessible"),
                                     "root capability after link substitution", timeout=15)
                        finally:
                            schematic_root.unlink()
                    moved_root.rename(schematic_root)
                    wait_for(lambda: schematic_status(None), "root capability after restoration", timeout=15)
                    print("read-only root capabilities refreshed after removal and restoration")
            if name == "fawe":
                def reload_inventory(previous):
                    minecraft.stdin.write("mcclaude reload\n")
                    minecraft.stdin.flush()
                    result = wait_for(lambda: read_inventory(previous), "new inventory after config reload")
                    return result["features"]["worldedit"]

                corrupt = server / "plugins/unverifiable.jar"
                corrupt.write_bytes(b"not a jar")
                denied = reload_inventory(we["inventory_refreshed_at"])
                assert denied["unavailable_reason"] == "worldedit_jar_inventory_unavailable", denied
                corrupt.unlink()
                restored = reload_inventory(denied["inventory_refreshed_at"])
                assert restored["implementation"] == "fawe" and restored["available"], restored
                assert restored["operation_registry"]["epoch"] == epoch
                mcp.tool("worldedit_operation_status", error="worldedit_operation_not_found", operation_id=unregistered)
                mcp.tool("worldedit_execute_plan", error="worldedit_preview_stale",
                         plan_id=previous_plan, idempotency_key=str(uuid4()))
            if analysis_abort and name in {"fawe", "worldedit"}:
                check_analysis_abort(mcp, world_id, work / "relay.log")
            print(f"{name}: {we['implementation']} {we['version']} {we['unavailable_reason']}")
        except Exception:
            print(f"Disposable logs: {work}")
            raise
        finally:
            if minecraft.poll() is None:
                minecraft.stdin.write("stop\n")
                minecraft.stdin.flush()
                try: minecraft.wait(timeout=25)
                except subprocess.TimeoutExpired: minecraft.kill()
            for process in (mcp_process, relay):
                if process.poll() is None:
                    process.terminate()
                    try: process.wait(timeout=10)
                    except subprocess.TimeoutExpired: process.kill()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server", type=Path, required=True)
    parser.add_argument("--fawe", type=Path, required=True)
    parser.add_argument("--worldedit", type=Path, required=True)
    parser.add_argument("--bluemap", type=Path, help="Also test BlueMap with its built-in webserver disabled")
    parser.add_argument("--capture", action="store_true", help="Exercise a BlueMap and FAWE fixture with a disposable loopback webserver")
    parser.add_argument("--bluemap-client", type=Path, help="Reuse a previously downloaded Minecraft 26.3 client jar in the disposable fixture")
    parser.add_argument("--legacy-plugin", type=Path, help="Also test a phase 1 McClaude jar")
    parser.add_argument("--case", choices=("none", "fawe", "worldedit", "both", "bluemap", "legacy"))
    darwin = parser.add_mutually_exclusive_group()
    darwin.add_argument("--darwin-quarantine", action="store_true", help="Check production schematic denial on an unsupported Mac JVM")
    darwin.add_argument("--darwin-schematics", action="store_true", help="Require native Apple Silicon schematic I/O and editor interchange")
    parser.add_argument("--geometry", action="store_true", help="Also test phase-5 geometry and multipart builds")
    parser.add_argument("--terrain", action="store_true", help="Also test phase-6 terrain and sampled region analysis")
    parser.add_argument("--analysis-abort", action="store_true", help="Also test MCP abort releasing a signed analysis slot")
    parser.add_argument("--accept-eula", action="store_true", required=True)
    args = parser.parse_args()
    if args.darwin_quarantine and (sys.platform != "darwin" or args.case not in {"fawe", "worldedit"}):
        parser.error("--darwin-quarantine requires macOS and --case fawe or --case worldedit")
    if args.darwin_schematics and (sys.platform != "darwin" or platform.machine() != "arm64"
                                  or args.case not in {"fawe", "worldedit"}):
        parser.error("--darwin-schematics requires native arm64 macOS and --case fawe or --case worldedit")
    for name, jars in (("none", []), ("fawe", [args.fawe]),
                       ("worldedit", [args.worldedit]), ("both", [args.fawe, args.worldedit])):
        if args.case is None or name == args.case:
            run_case(name, args.server, jars, darwin_quarantine=args.darwin_quarantine,
                     darwin_schematics=args.darwin_schematics, geometry=args.geometry, terrain=args.terrain,
                     analysis_abort=args.analysis_abort)
    if args.bluemap and args.case in (None, "bluemap"):
        run_case("bluemap", args.server, [args.bluemap, args.fawe] if args.capture else [args.bluemap],
                 capture=args.capture, bluemap_client=args.bluemap_client)
    if args.legacy_plugin and args.case in (None, "legacy"):
        run_case("legacy", args.server, [], args.legacy_plugin)


if __name__ == "__main__":
    main()

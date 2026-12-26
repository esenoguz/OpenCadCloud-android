"""Run standalone host tests. POSIX reader and device Vulkan tests run separately."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

TESTS = Path(__file__).resolve().parent
ROOT = TESTS.parents[3]
PORTABLE = (
    "batch_packet", "clip_depth", "insert_boundary", "inverted_boundary",
    "direct_sections",
    "ordered_materials",
    "dimension_batches",
    "draw_visibility",
    "arc_directions", "block_capture", "geocore", "geocore_scene",
    "geometry_upload", "hatch_reuse", "hatch_scan", "markup_note", "motion_detail", "motion_lod",
    "nested_spline", "pen_widths", "pick_tile", "placement_mask", "placement_style", "point_marker",
    "polygon_fill", "polyline_width", "preview_grid", "snap_curve", "spline_evaluation", "upload_ranges",
)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--compiler", default=os.environ.get("CXX", "c++"))
    parser.add_argument("--libcxx", action="store_true", help="Use the Android reference C++ standard library with Clang")
    parser.add_argument("names", nargs="*")
    args = parser.parse_args()
    compiler = [args.compiler]
    if Path(args.compiler).stem == "zig":
        compiler.append("c++")
    if args.libcxx:
        compiler.append("-stdlib=libc++")
    for name in args.names or PORTABLE:
        if name not in PORTABLE:
            parser.error(f"Unknown portable test {name}")
        with tempfile.TemporaryDirectory(prefix="occ-test-") as temp:
            exe = Path(temp) / ("test.exe" if os.name == "nt" else "test")
            subprocess.run([
                *compiler, "-std=c++17", "-O1", "-UNDEBUG", "-D_USE_MATH_DEFINES", "-ffp-contract=off",
                "-I", ROOT / "OpenCadCloud-Viewer",
                "-I", ROOT / "third-party/libredwg-0.14/include",
                TESTS / f"{name}_test.cpp",
                "-o", exe,
            ], cwd=temp, check=True)
            subprocess.run([exe], cwd=temp, timeout=90, check=True)
            print(f"PASS {name}", flush=True)


if __name__ == "__main__":
    main()

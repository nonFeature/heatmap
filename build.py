import argparse
import hashlib
import os
import subprocess
import sys
from pathlib import Path

if sys.platform == "win32":
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if callable(reconfigure):
            reconfigure(encoding="utf-8", errors="replace")

ROOT_DIR = Path(__file__).parent.resolve()
DEX_SRC_DIR = ROOT_DIR / "dex_src"
OUT_DEX = ROOT_DIR / "heatmap" / "res" / "dex" / "gh_heatmap.dex"
INLINE_BOT_FILE = ROOT_DIR / "heatmap" / "src" / "utils" / "inline.py"
PROD_BOT = "nonHeatbot"
TEST_BOT = f"test{PROD_BOT}"


def apply_test_bot() -> str | None:
    """INLINE_BOT -> test<prod> на время упаковки. Возвращает исходник для восстановления."""
    content = INLINE_BOT_FILE.read_text(encoding="utf-8")
    needle = f'INLINE_BOT = "{PROD_BOT}"'
    if needle not in content:
        print(f"❌ '{needle}' not found in {INLINE_BOT_FILE.relative_to(ROOT_DIR)}")
        return None
    INLINE_BOT_FILE.write_text(content.replace(needle, f'INLINE_BOT = "{TEST_BOT}"'), encoding="utf-8")
    print(f"🧪 TEST build: inline bot @{TEST_BOT}")
    return content


def parse_args() -> tuple[argparse.Namespace, list[str]]:
    parser = argparse.ArgumentParser(description="Build Heatmap Elyx plugin (.eaf)")
    parser.add_argument("--no-dex", "--skip-dex", action="store_true", dest="no_dex", help="Skip Kotlin -> DEX compilation")
    parser.add_argument("--no-lint", action="store_true", help="Skip ruff and ty checks")
    parser.add_argument("--no-minify", action="store_true", help="Use D8 instead of R8 shrinking for DEX")
    parser.add_argument("--test", action="store_true", help="Build against the test inline bot (test<prod bot name>)")
    parser.add_argument("-n", "--no-compile", action="store_true", help="Pack .py sources without .pyc compilation")
    parser.add_argument("-c", "--compile", type=int, default=2, choices=[0, 1, 2], help="Python bytecode optimization level (default: 2)")
    return parser.parse_known_args()


def check_java() -> str | None:
    try:
        subprocess.run(["java", "-version"], check=True, capture_output=True)
        return "java"
    except Exception:
        pass
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        java_exe = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if java_exe.exists():
            return str(java_exe)
    return None


def get_tools_dir() -> Path:
    local = ROOT_DIR / ".tools"
    if (local / "android.jar").exists():
        return local
    for sibling in (ROOT_DIR.parent / "sync_powersaver_repo" / ".tools", ROOT_DIR.parent / "LiteGram" / ".tools"):
        if (sibling / "android.jar").exists():
            return sibling
    return local


def compile_kotlin_to_dex(minify: bool) -> bool:
    kt_files = sorted(DEX_SRC_DIR.rglob("*.kt"))
    if not kt_files:
        return True

    build_dir = ROOT_DIR / "build"
    build_dir.mkdir(exist_ok=True)
    hash_file = build_dir / "kt_hash.txt"

    hash_content = b"".join(f.read_bytes() for f in kt_files) + str(minify).encode("utf-8") + b"elyx_dex_v1"
    current_hash = hashlib.md5(hash_content).hexdigest()
    if hash_file.exists() and OUT_DEX.exists() and hash_file.read_text(encoding="utf-8").strip() == current_hash:
        print("Kotlin files unchanged. Skipping compilation.")
        return True

    java_exe = check_java()
    if not java_exe:
        print("❌ Java is required to compile Kotlin files. Install JDK 21 and add it to PATH.")
        return False

    tools_dir = get_tools_dir()
    kotlinc_home = tools_dir / "kotlinc"
    preloader_jar = kotlinc_home / "lib" / "kotlin-preloader.jar"
    compiler_jar = kotlinc_home / "lib" / "kotlin-compiler.jar"
    kt_stdlib_jar = kotlinc_home / "lib" / "kotlin-stdlib.jar"
    android_jar = tools_dir / "android.jar"
    d8_jar = tools_dir / "d8.jar"
    xposed_jar = tools_dir / "xposed-api.jar"

    for required in (preloader_jar, compiler_jar, android_jar, d8_jar, xposed_jar):
        if not required.exists():
            print(f"❌ Toolchain file missing: {required} (expected in {tools_dir})")
            return False

    print("🧩 Compiling Kotlin sources...")
    jar_path = build_dir / "classes.jar"
    sep = ";" if os.name == "nt" else ":"
    classpath = f"{android_jar}{sep}{xposed_jar}"

    cmd_kotlinc = [
        java_exe,
        "-cp",
        str(preloader_jar),
        "org.jetbrains.kotlin.preloading.Preloader",
        "-cp",
        str(compiler_jar),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        *[str(p) for p in kt_files],
        "-d",
        str(jar_path),
        "-classpath",
        classpath,
        "-jvm-target",
        "1.8",
    ]
    if minify:
        cmd_kotlinc.extend(["-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions"])

    try:
        subprocess.run(cmd_kotlinc, check=True)
    except Exception as exc:
        print(f"❌ Failed to compile Kotlin: {exc}")
        return False

    dex_out_dir = build_dir / "dex_out"
    dex_out_dir.mkdir(exist_ok=True)
    for existing in dex_out_dir.glob("*.dex"):
        existing.unlink(missing_ok=True)

    if minify:
        print("⚡ Minifying and converting to DEX (R8)...")
        rules_file = build_dir / "r8_rules.pro"
        rules_file.write_text(
            "-dontwarn **\n"
            "-repackageclasses ''\n"
            "-allowaccessmodification\n"
            "-overloadaggressively\n\n"
            "-assumenosideeffects class kotlin.jvm.internal.Intrinsics {\n"
            "    public static void checkNotNullParameter(java.lang.Object, java.lang.String);\n"
            "    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);\n"
            "    public static void checkNotNull(java.lang.Object);\n"
            "    public static void checkNotNull(java.lang.Object, java.lang.String);\n"
            "    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);\n"
            "    public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);\n"
            "}\n\n"
            "-keep class non.feature.ghheatmap.** {\n"
            "    *;\n"
            "}\n\n"
            "-keepclassmembers class * extends de.robv.android.xposed.XC_MethodHook {\n"
            "    protected void beforeHookedMethod(de.robv.android.xposed.XC_MethodHook$MethodHookParam);\n"
            "    protected void afterHookedMethod(de.robv.android.xposed.XC_MethodHook$MethodHookParam);\n"
            "}\n",
            encoding="utf-8",
        )
        stdlib_args = ["--lib", str(kt_stdlib_jar)] if kt_stdlib_jar.exists() else []
        cmd_dex = [
            java_exe,
            "-cp",
            str(d8_jar),
            "com.android.tools.r8.R8",
            str(jar_path),
            "--output",
            str(dex_out_dir),
            "--lib",
            str(android_jar),
            "--lib",
            str(xposed_jar),
            *stdlib_args,
            "--min-api",
            "26",
            "--pg-conf",
            str(rules_file),
            "--release",
            "--no-data-resources",
        ]
    else:
        print("🔁 Converting to DEX (D8)...")
        cmd_dex = [
            java_exe,
            "-cp",
            str(d8_jar),
            "com.android.tools.r8.D8",
            str(jar_path),
            "--output",
            str(dex_out_dir),
            "--lib",
            str(android_jar),
            "--lib",
            str(xposed_jar),
            "--min-api",
            "26",
        ]

    try:
        subprocess.run(cmd_dex, check=True)
    except Exception as exc:
        print(f"❌ Failed to run DEX converter: {exc}")
        return False

    dex_path = dex_out_dir / "classes.dex"
    if not dex_path.exists():
        print("❌ classes.dex not found!")
        return False

    OUT_DEX.parent.mkdir(parents=True, exist_ok=True)
    OUT_DEX.write_bytes(dex_path.read_bytes())
    hash_file.write_text(current_hash, encoding="utf-8")
    print(f"💉 DEX ready: {OUT_DEX.relative_to(ROOT_DIR)} ({OUT_DEX.stat().st_size / 1024:.1f} KB)")
    return True


def run_linter() -> bool:
    print("🔍 Running Ruff and ty...")
    subprocess.run(["ruff", "check", ".", "--fix"], cwd=str(ROOT_DIR), capture_output=True)
    subprocess.run(["ruff", "format", "."], cwd=str(ROOT_DIR), capture_output=True)

    result = subprocess.run(["ruff", "check", "."], cwd=str(ROOT_DIR), capture_output=True, text=True)
    if result.returncode != 0:
        print(f"❌ Ruff issues found:\n{result.stdout}\n{result.stderr}")
        return False

    ty_result = subprocess.run(["ty", "check"], cwd=str(ROOT_DIR), capture_output=True, text=True)
    if ty_result.returncode != 0:
        print(f"❌ Type issues found:\n{ty_result.stdout}\n{ty_result.stderr}")
        return False

    print("✅ Code is clean. Proceeding to build...")
    return True


def main() -> None:
    args, unknown = parse_args()
    if not args.no_dex and not compile_kotlin_to_dex(minify=not args.no_minify):
        sys.exit(1)
    if not args.no_lint and not run_linter():
        sys.exit(1)

    cmd = ["uv", "run", "--python", "3.11", "--with", "elyxbuilder-cli", "elyb", "build"]
    if args.no_compile:
        cmd.append("-a")
    else:
        cmd.extend(["-c", str(args.compile)])
    cmd.extend(unknown)

    print(f"📦 Running: {' '.join(cmd)}")
    env = os.environ.copy()
    py_dir = str(Path(sys.executable).resolve().parent)
    path_parts = [p for p in env.get("PATH", "").split(os.pathsep) if p and "WindowsApps" not in p]
    env["PATH"] = os.pathsep.join([py_dir, *path_parts])
    original_inline = None
    if args.test:
        original_inline = apply_test_bot()
        if original_inline is None:
            sys.exit(1)
    try:
        res = subprocess.run(cmd, cwd=str(ROOT_DIR), env=env)
    finally:
        if original_inline is not None:
            INLINE_BOT_FILE.write_text(original_inline, encoding="utf-8")
    if res.returncode != 0:
        sys.exit(res.returncode)
    if args.test:
        artifact = ROOT_DIR / "builds" / "Heatmap.eaf"
        test_artifact = artifact.with_name("Heatmap-test.eaf")
        if artifact.exists():
            test_artifact.unlink(missing_ok=True)
            artifact.rename(test_artifact)
            print(f"🧪 TEST artifact: {test_artifact.relative_to(ROOT_DIR)}")


if __name__ == "__main__":
    main()

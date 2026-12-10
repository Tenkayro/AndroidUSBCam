import { existsSync, mkdirSync, readFileSync, renameSync, copyFileSync, rmSync, chmodSync, statSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { randomBytes } from "node:crypto";
import { release } from "./release";
import version from "../version.json";
import {
  banner,
  createWorkflow,
  formatBytes,
  printError,
  runCommand,
  runGradle,
  setVerbose,
  style,
  summary,
  type StepContext,
} from "./ui";

const root = resolve(import.meta.dir, "..");
process.chdir(root);
const windows = process.platform === "win32";
const user = process.env.USERPROFILE ?? process.env.HOME ?? "";
const detectedSdk = [
  process.env.ANDROID_HOME,
  process.env.ANDROID_SDK_ROOT,
  windows ? join(process.env.LOCALAPPDATA ?? "", "Android", "Sdk") : join(user, "Android", "Sdk"),
  join(user, "Library", "Android", "sdk"),
].find(path => path && existsSync(join(path, "platform-tools")));
if (!detectedSdk) throw Error("Android SDK fehlt. ANDROID_HOME auf den SDK-Ordner setzen.");
const sdk = detectedSdk;

const executable = (name: string) => windows ? name + ".exe" : name;
const javaOnPath = Bun.which(executable("javac"));
const detectedJavaHome = [
  process.env.JAVA_HOME,
  javaOnPath && dirname(dirname(javaOnPath)),
  windows && "C:/Program Files/Android/Android Studio/jbr",
  "/Applications/Android Studio.app/Contents/jbr/Contents/Home",
].find(path => typeof path === "string" && existsSync(join(path, "bin", executable("javac"))));
if (typeof detectedJavaHome !== "string") throw Error("JDK fehlt. JAVA_HOME auf ein JDK ab Version 17 setzen.");
const javaHome = detectedJavaHome;
const javaBin = join(javaHome, "bin", executable("java"));
const keytoolBin = join(javaHome, "bin", executable("keytool"));
const env: NodeJS.ProcessEnv = { ...process.env, JAVA_HOME: javaHome, ANDROID_HOME: sdk, ANDROID_SDK_ROOT: sdk };
const adb = join(sdk, "platform-tools", executable("adb"));
const sdkPackages = ["platform-tools", "build-tools;37.0.0", "ndk;28.2.13676358", "platforms;android-37.0"];
const buildTools = join(sdk, "build-tools", "37.0.0");
const signing = join(root, ".dev", "signing");
const properties = join(signing, "release.properties");
const keystore = join(signing, "release.p12");

function gradleArgs(args: string[]): string[] {
  return [
    javaBin,
    "-classpath",
    join(root, "gradle", "wrapper", "gradle-wrapper.jar"),
    "org.gradle.wrapper.GradleWrapperMain",
    "--project-cache-dir",
    ".dev/cache",
    "--console=plain",
    ...args,
  ];
}

async function detectDevice(ctx?: StepContext): Promise<{ serial: string; command: string[] }> {
  const requested = process.env.ANDROID_SERIAL;
  if (requested) {
    ctx?.note(requested);
    return { serial: requested, command: [adb, "-s", requested] };
  }
  ctx?.status("ADB-Geräte suchen");
  const result = await runCommand([adb, "devices"], {
    env,
    errorMessage: "ADB konnte die Geräte nicht auflisten.",
    streamToConsole: false,
  });
  const connected = result.stdout.split(/\r?\n/)
    .flatMap(line => line.match(/^(\S+)\s+device\s*$/)?.[1] ?? []);
  if (connected.length !== 1) {
    throw Error(connected.length === 0
      ? "Kein autorisiertes ADB-Gerät. USB-Debugging prüfen."
      : "Mehrere ADB-Geräte verfügbar. ANDROID_SERIAL auf die gewünschte Seriennummer setzen.");
  }
  ctx?.note(connected[0]);
  return { serial: connected[0], command: [adb, "-s", connected[0]] };
}

async function releaseKey(ctx?: StepContext) {
  const initialized = existsSync(properties);
  if (initialized !== existsSync(keystore)) {
    throw Error("Release-Signatur unvollständig. release.properties und release.p12 gemeinsam wiederherstellen.");
  }
  if (initialized) {
    ctx?.note("Vorhanden");
    return;
  }
  ctx?.status("Erstelle PKCS12-Schlüssel");
  mkdirSync(signing, { recursive: true, mode: 0o700 });
  const password = randomBytes(32).toString("hex");
  await runCommand([
    keytoolBin, "-genkeypair", "-noprompt",
    "-keystore", keystore, "-storetype", "PKCS12", "-alias", "usbcam",
    "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000", "-dname", "CN=Tenkayro",
    "-storepass:env", "USBCAM_KEY_PASSWORD",
  ], { env: { ...env, USBCAM_KEY_PASSWORD: password }, errorMessage: "Release-Schlüssel konnte nicht erstellt werden." });
  chmodSync(keystore, 0o600);
  writeFileSync(properties, "password=" + password + "\n", { mode: 0o600, flag: "wx" });
  ctx?.note("Neu erstellt");
}

async function debugKey(ctx?: StepContext) {
  const file = join(signing, "debug.keystore");
  if (existsSync(file)) {
    ctx?.note("Vorhanden");
    return;
  }
  ctx?.status("Erstelle Debug-Keystore");
  mkdirSync(signing, { recursive: true, mode: 0o700 });
  await runCommand([
    keytoolBin, "-genkeypair", "-noprompt",
    "-keystore", file, "-alias", "androiddebugkey", "-storepass", "android", "-keypass", "android",
    "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000", "-dname", "CN=Android Debug",
  ], { env, errorMessage: "Debug-Schlüssel konnte nicht erstellt werden." });
  ctx?.note("Neu erstellt");
}

function wrapperGradleVersion(): string {
  const wrapperProps = join(root, "gradle", "wrapper", "gradle-wrapper.properties");
  if (!existsSync(wrapperProps)) return "Gradle";
  const match = readFileSync(wrapperProps, "utf8").match(/gradle-([0-9]+(?:\.[0-9]+)*)/);
  return match ? `Gradle ${match[1]}` : "Gradle";
}

async function checkToolchain(ctx?: StepContext, verifyGradleCli = true) {
  ctx?.status("SDK-Komponenten prüfen");
  const required = [adb, buildTools, join(sdk, "ndk", "28.2.13676358"), join(sdk, "platforms", "android-37.0")];
  const missing = required.filter(path => !existsSync(path));
  if (missing.length) {
    throw Error("SDK-Komponenten fehlen: " + missing.join(", ") +
      ". Mit sdkmanager installieren: " + sdkPackages.map(name => '"' + name + '"').join(" "));
  }
  ctx?.status(verifyGradleCli ? "Java, ADB & Gradle prüfen" : "Java & ADB prüfen");
  const [javaRes, adbRes, gradleRes] = await Promise.all([
    runCommand([javaBin, "-version"], { env, streamToConsole: false, errorMessage: "Java konnte nicht gestartet werden." }),
    runCommand([adb, "version"], { env, streamToConsole: false, errorMessage: "ADB konnte nicht gestartet werden." }),
    verifyGradleCli
      ? runCommand(gradleArgs(["--version"]), { env, streamToConsole: false, errorMessage: "Gradle konnte nicht gestartet werden." })
      : Promise.resolve(null),
  ]);
  const javaVer = (javaRes.stderr || javaRes.stdout).split(/\r?\n/)[0]?.trim() ?? "JDK";
  const adbVer = adbRes.stdout.split(/\r?\n/)[0]?.trim() ?? "ADB";
  const gradleVer = gradleRes
    ? (gradleRes.stdout.match(/Gradle\s+[^\s]+/)?.[0] ?? "Gradle")
    : wrapperGradleVersion();
  ctx?.note(`${gradleVer} · Bun ${Bun.version}`);
  return { javaVer, adbVer, gradleVer };
}

function apkName(variant: "release" | "debug") {
  return variant === "release" ? version.asset : "USBCam-debug.apk";
}

function stageApk(variant: "release" | "debug", target: string) {
  const source = join(".dev", "gradle", "app", "outputs", "apk", variant, "app-" + variant + ".apk");
  mkdirSync(dirname(target), { recursive: true });
  const staged = target + "." + process.pid + ".tmp";
  copyFileSync(source, staged);
  renameSync(staged, target);
}

async function assembleApk(variant: "release" | "debug", ctx: StepContext) {
  const task = variant === "release" ? ":app:assembleRelease" : ":app:assembleDebug";
  const estimated = variant === "release" ? 88 : 85;
  await runGradle(gradleArgs([task]), env, ctx, estimated, `${variant}-Build fehlgeschlagen.`);
}

function printHelp() {
  banner("USBCam CLI", `v${version.versionName}`);
  const rows: Array<[string, string]> = [
    ["bun run setup", "Toolchain, SDK und Signaturschlüssel prüfen"],
    ["bun run debug", "Debug-APK bauen (.dev/build/USBCam-debug.apk)"],
    ["bun run build", "Release-APK bauen (.dev/build/USBCam-release.apk)"],
    ["bun run check [device]", "Unit-Tests, Lint & Builds (optional auf ADB-Gerät)"],
    ["bun run install [debug|release]", "APK auf verbundenes ADB-Gerät installieren"],
    ["bun run release [verify]", "Release lokal prüfen oder auf GitHub veröffentlichen"],
    ["bun run logs", "Gefiltertes Live-Logcat vom ADB-Gerät anzeigen"],
    ["bun run clean", "Gradle- und lokale Build-/Cache-Ordner leeren"],
    ["bun run typecheck", "TypeScript-Prüfung für .dev/*.ts"],
    ["Option: --verbose (-v)", "Vollständige Konsolenausgabe der Unterprozesse"],
  ];
  const width = rows.reduce((max, [cmd]) => Math.max(max, cmd.length), 0);
  for (const [cmd, desc] of rows) {
    console.log(`  ${style.cyan(cmd.padEnd(width))}  ${style.dim(desc)}`);
  }
  console.log("");
}

async function main() {
  const rawArgs = Bun.argv.slice(2);
  const args: string[] = [];
  for (const arg of rawArgs) {
    if (arg === "--verbose" || arg === "-v") setVerbose(true);
    else args.push(arg);
  }

  const command = args[0];
  const subArg = args[1];

  switch (command) {
    case "help":
    case "--help":
    case "-h": {
      printHelp();
      return;
    }
    case "release": {
      if (subArg && subArg !== "verify") {
        throw Error("Verwendung: bun run release erhöht die Patchversion und commitet und pusht die Projektänderungen. bun run release verify prüft die aktuelle Version lokal.");
      }
      await release({
        root,
        buildTools,
        executable,
        env,
        keystore,
        properties,
        java: javaBin,
        keytool: keytoolBin,
        checkToolchain: async ctx => { await checkToolchain(ctx, false); },
        build: async (destination, ctx) => {
          await assembleApk("release", ctx);
          stageApk("release", destination);
        },
      }, subArg === "verify");
      return;
    }
    case "setup": {
      banner("USBCam Setup", "Toolchain & Schlüssel");
      const workflow = createWorkflow(3);
      const info = await workflow.step("Toolchain prüfen", ctx => checkToolchain(ctx));
      await workflow.step("Release-Schlüssel prüfen", ctx => releaseKey(ctx));
      await workflow.step("Debug-Schlüssel prüfen", ctx => debugKey(ctx));
      summary([
        ["Bun", Bun.version],
        ["SDK", sdk],
        ["JDK", info.javaVer],
        ["Gradle", info.gradleVer],
        ["ADB", info.adbVer],
      ], workflow.elapsedMs());
      return;
    }
    case "build":
    case "debug": {
      const variant = command === "build" ? "release" : "debug";
      const target = join(".dev", "build", apkName(variant));
      banner(`USBCam ${variant === "release" ? "Release" : "Debug"}-Build`, apkName(variant));
      const workflow = createWorkflow(3);
      await workflow.step(
        variant === "release" ? "Release-Schlüssel prüfen" : "Debug-Schlüssel prüfen",
        ctx => variant === "release" ? releaseKey(ctx) : debugKey(ctx),
      );
      await workflow.step(
        variant === "release" ? "Release-APK bauen" : "Debug-APK bauen",
        ctx => assembleApk(variant, ctx),
      );
      await workflow.step("APK bereitstellen", ctx => {
        if (variant === "release") rmSync(target + ".sha256", { force: true });
        stageApk(variant, target);
        ctx.note(formatBytes(statSync(target).size));
      });
      summary([
        ["Variante", variant],
        ["APK", resolve(target)],
        ["Größe", formatBytes(statSync(target).size)],
      ], workflow.elapsedMs());
      return;
    }
    case "install": {
      const variant = subArg === "debug" ? "debug" : "release";
      const file = join(".dev", "build", apkName(variant));
      banner("USBCam Installation", `${variant} · ${apkName(variant)}`);
      const workflow = createWorkflow(3);
      await workflow.step("APK prüfen", async ctx => {
        if (existsSync(file)) {
          ctx.note(`Vorhanden · ${formatBytes(statSync(file).size)}`);
          return;
        }
        await (variant === "release" ? releaseKey() : debugKey());
        await assembleApk(variant, ctx);
        if (variant === "release") rmSync(file + ".sha256", { force: true });
        stageApk(variant, file);
        ctx.note(formatBytes(statSync(file).size));
      });
      const device = await workflow.step("ADB-Gerät erkennen", ctx => detectDevice(ctx));
      await workflow.step("APK installieren", async ctx => {
        ctx.status(`→ ${device.serial}`);
        await runCommand([...device.command, "install", "-r", file], {
          env,
          errorMessage: "APK-Installation fehlgeschlagen.",
        });
        ctx.note("Installiert");
      });
      summary([
        ["Variante", variant],
        ["Gerät", device.serial],
        ["APK", resolve(file)],
        ["Größe", formatBytes(statSync(file).size)],
      ], workflow.elapsedMs());
      return;
    }
    case "logs": {
      const device = await detectDevice();
      banner("USBCam Live-Logs", device.serial);
      console.log(style.dim("  Filter: USBCam:V  libuvc:W  AndroidRuntime:E  (Beenden mit Strg+C)\n"));
      const proc = Bun.spawn([...device.command, "logcat", "-v", "threadtime", "USBCam:V", "libuvc:W", "AndroidRuntime:E", "*:S"], {
        env,
        stdin: "inherit",
        stdout: "inherit",
        stderr: "inherit",
      });
      const code = await proc.exited;
      if (code !== 0) process.exit(code);
      return;
    }
    case "clean": {
      banner("USBCam Bereinigung", "Gradle & .dev-Cache");
      const workflow = createWorkflow(2);
      await workflow.step("Gradle clean ausführen", ctx =>
        runGradle(gradleArgs(["clean"]), env, ctx, 12, "Gradle clean fehlgeschlagen."));
      await workflow.step("Lokale Build- & Cache-Ordner löschen", ctx => {
        const dirs = ["build", "gradle", "native", "cache", "kotlin"];
        for (const dir of dirs) {
          rmSync(join(root, ".dev", dir), { recursive: true, force: true });
        }
        ctx.note(`${dirs.length} Ordner`);
      });
      summary([
        ["Status", "Bereinigt"],
      ], workflow.elapsedMs());
      return;
    }
    case "check": {
      const withDevice = subArg === "device";
      banner("USBCam Prüfung", withDevice ? "Unit-Tests, Lint, Builds & Gerät" : "Unit-Tests, Lint & Builds");
      const workflow = createWorkflow(withDevice ? 5 : 2);
      await workflow.step("Debug-Schlüssel prüfen", ctx => debugKey(ctx));
      await workflow.step("Unit-Tests, Lint & APKs bauen", ctx =>
        runGradle(
          gradleArgs([":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleDebug", ":app:assembleDebugAndroidTest"]),
          env,
          ctx,
          129,
          "Prüfung fehlgeschlagen.",
        ));

      if (withDevice) {
        const outputs = join(".dev", "gradle", "app", "outputs", "apk");
        const device = await workflow.step("ADB-Gerät erkennen", ctx => detectDevice(ctx));
        await workflow.step("Debug- & Test-APK installieren", async ctx => {
          ctx.status("Debug-APK");
          await runCommand([...device.command, "install", "-r", join(outputs, "debug", "app-debug.apk")], {
            env,
            errorMessage: "Installation der Debug-APK fehlgeschlagen.",
          });
          ctx.status("Test-APK");
          await runCommand([...device.command, "install", "-r", join(outputs, "androidTest", "debug", "app-debug-androidTest.apk")], {
            env,
            errorMessage: "Installation der Test-APK fehlgeschlagen.",
          });
          ctx.note("Installiert");
        });
        const reportSummary = await workflow.step("Instrumentierte Tests ausführen", async ctx => {
          let passed = 0;
          const res = await runCommand([
            ...device.command, "shell", "am", "instrument", "-w",
            "de.tenkayro.usbcam.debug.test/androidx.test.runner.AndroidJUnitRunner",
          ], {
            env,
            streamToConsole: false,
            errorMessage: "Instrumentierte Tests fehlgeschlagen.",
            onLine(line) {
              const testMatch = line.match(/^\s*INSTRUMENTATION_STATUS:\s*test=(.+)$/);
              if (testMatch) {
                passed++;
                ctx.status(testMatch[1].trim());
              }
            },
          });
          const okMatch = res.stdout.match(/^OK \((\d+) tests?\)\s*$/m);
          if (!okMatch) {
            throw Error("Instrumentierte Tests unvollständig:\n" + res.stdout.trim());
          }
          ctx.note(`${okMatch[1]} Tests OK`);
          return `${okMatch[1]} Tests bestanden (${device.serial})`;
        });
        summary([
          ["Unit-Tests & Lint", "Bestanden"],
          ["Gerätetests", reportSummary],
        ], workflow.elapsedMs());
        return;
      }

      summary([
        ["Unit-Tests", "Bestanden"],
        ["Lint", "0 Fehler"],
        ["APKs", "Debug + AndroidTest"],
      ], workflow.elapsedMs());
      return;
    }
    default: {
      printHelp();
      throw Error(command ? `Unbekannter Befehl: ${command}` : "Kein Befehl angegeben.");
    }
  }
}

try {
  await main();
} catch (error) {
  printError(error);
  process.exit(1);
}

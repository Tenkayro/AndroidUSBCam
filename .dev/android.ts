import { existsSync, mkdirSync, renameSync, writeFileSync, copyFileSync, rmSync, chmodSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { randomBytes } from "node:crypto";
import { release } from "./release";
import version from "../version.json";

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
const javaHome = [
  process.env.JAVA_HOME,
  javaOnPath && dirname(dirname(javaOnPath)),
  windows && "C:/Program Files/Android/Android Studio/jbr",
  "/Applications/Android Studio.app/Contents/jbr/Contents/Home",
].find(path => typeof path === "string" && existsSync(join(path, "bin", executable("javac"))));
if (typeof javaHome !== "string") throw Error("JDK fehlt. JAVA_HOME auf ein JDK ab Version 17 setzen.");
const env = { ...process.env, JAVA_HOME: javaHome, ANDROID_HOME: sdk, ANDROID_SDK_ROOT: sdk };
const adb = join(sdk, "platform-tools", executable("adb"));
const sdkPackages = ["platform-tools", "build-tools;37.0.0", "ndk;28.2.13676358", "platforms;android-37.0"];
const buildTools = join(sdk, "build-tools", "37.0.0");
const signing = join(root, ".dev", "signing");
const properties = join(signing, "release.properties");
const keystore = join(signing, "release.p12");

function run(command: string[], extraEnv: Record<string, string> = {}) {
  const result = Bun.spawnSync(command, { env: { ...env, ...extraEnv }, stdin: "inherit", stdout: "inherit", stderr: "inherit" });
  if (result.exitCode !== 0) {
    if (Bun.argv[2] === "release") throw Error("Release-Build fehlgeschlagen (Exitcode " + (result.exitCode ?? 1) + ").");
    process.exit(result.exitCode || 1);
  }
}

function deviceCommand(): string[] {
  const requested = process.env.ANDROID_SERIAL;
  if (requested) return [adb, "-s", requested];
  const result = Bun.spawnSync([adb, "devices"], { env, stderr: "inherit" });
  if (result.exitCode !== 0) throw Error("ADB konnte die Geräte nicht auflisten.");
  const connected = result.stdout.toString().split(/\r?\n/)
    .flatMap(line => line.match(/^(\S+)\s+device\s*$/)?.[1] ?? []);
  if (connected.length !== 1) {
    throw Error(connected.length === 0 ? "Kein autorisiertes ADB-Gerät. USB-Debugging prüfen."
      : "Mehrere ADB-Geräte verfügbar. ANDROID_SERIAL auf die gewünschte Seriennummer setzen.");
  }
  return [adb, "-s", connected[0]];
}

function gradle(...args: string[]) {
  const java = join(javaHome as string, "bin", executable("java"));
  run([java, "-classpath", join(root, "gradle", "wrapper", "gradle-wrapper.jar"),
    "org.gradle.wrapper.GradleWrapperMain", "--project-cache-dir", ".dev/cache", "--console=plain", ...args]);
}

function releaseKey() {
  const initialized = existsSync(properties);
  if (initialized !== existsSync(keystore)) {
    throw Error("Release-Signatur unvollständig. release.properties und release.p12 gemeinsam wiederherstellen.");
  }
  if (initialized) return;
  mkdirSync(signing, { recursive: true, mode: 0o700 });
  const password = randomBytes(32).toString("hex");
  run([join(javaHome as string, "bin", executable("keytool")), "-genkeypair", "-noprompt",
    "-keystore", keystore, "-storetype", "PKCS12", "-alias", "usbcam",
    "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000", "-dname", "CN=Tenkayro",
    "-storepass:env", "USBCAM_KEY_PASSWORD"], { USBCAM_KEY_PASSWORD: password });
  chmodSync(keystore, 0o600);
  writeFileSync(properties, "password=" + password + "\n", { mode: 0o600, flag: "wx" });
}

function debugKey() {
  const file = join(signing, "debug.keystore");
  if (existsSync(file)) return;
  mkdirSync(signing, { recursive: true, mode: 0o700 });
  run([join(javaHome as string, "bin", executable("keytool")), "-genkeypair", "-noprompt",
    "-keystore", file, "-alias", "androiddebugkey", "-storepass", "android", "-keypass", "android",
    "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000", "-dname", "CN=Android Debug"]);
}

function checkToolchain() {
  const required = [adb, buildTools, join(sdk, "ndk", "28.2.13676358"), join(sdk, "platforms", "android-37.0")];
  const missing = required.filter(path => !existsSync(path));
  if (missing.length) throw Error("SDK-Komponenten fehlen: " + missing.join(", ") +
    ". Mit sdkmanager installieren: " + sdkPackages.map(name => '"' + name + '"').join(" "));
  console.log("Bun " + Bun.version + "\nSDK " + sdk + "\nJDK " + javaHome);
  run([join(javaHome as string, "bin", executable("java")), "-version"]);
  run([adb, "version"]);
  gradle("--version");
}

function setup() {
  checkToolchain();
  releaseKey();
  debugKey();
}

function apkName(variant: "release" | "debug") {
  return variant === "release" ? version.asset : "USBCam-debug.apk";
}

function build(variant: "release" | "debug", preserveSigningKey = false,
    target = join(".dev", "build", apkName(variant))) {
  if (variant === "release") {
    if (preserveSigningKey && (!existsSync(keystore) || !existsSync(properties))) {
      throw Error("Der vorhandene Release-Schlüssel fehlt.");
    }
    if (!preserveSigningKey) releaseKey();
  } else debugKey();
  gradle(variant === "release" ? ":app:assembleRelease" : ":app:assembleDebug");
  const source = join(".dev", "gradle", "app", "outputs", "apk", variant, "app-" + variant + ".apk");
  mkdirSync(dirname(target), { recursive: true });
  const staged = target + "." + process.pid + ".tmp";
  copyFileSync(source, staged);
  renameSync(staged, target);
  if (!preserveSigningKey) {
    if (variant === "release") rmSync(target + ".sha256", { force: true });
    console.log(resolve(target));
  }
}

switch (Bun.argv[2]) {
  case "release": {
    try {
      if (Bun.argv[3] && Bun.argv[3] !== "verify") throw Error("Verwendung: bun run release erhöht die Patchversion und commitet und pusht die Projektänderungen. bun run release verify prüft die aktuelle Version lokal.");
      release({
        root, buildTools, executable, env, keystore, properties,
        java: join(javaHome, "bin", executable("java")),
        keytool: join(javaHome, "bin", executable("keytool")),
        build: destination => { checkToolchain(); build("release", true, destination); },
      }, Bun.argv[3] === "verify");
    } catch (error) {
      console.error(error instanceof Error ? error.message : String(error));
      process.exitCode = 1;
    }
    break;
  }
  case "setup": setup(); break;
  case "build": build("release"); break;
  case "debug": build("debug"); break;
  case "install": {
    const variant = Bun.argv[3] === "debug" ? "debug" : "release";
    const file = join(".dev", "build", apkName(variant));
    if (!existsSync(file)) build(variant);
    run([...deviceCommand(), "install", "-r", file]);
    break;
  }
  case "logs":
    run([...deviceCommand(), "logcat", "-v", "threadtime", "USBCam:V", "libuvc:W", "AndroidRuntime:E", "*:S"]);
    break;
  case "clean":
    gradle("clean");
    for (const dir of ["build", "gradle", "native", "cache", "kotlin"]) {
      rmSync(join(root, ".dev", dir), { recursive: true, force: true });
    }
    break;
  case "check":
    debugKey();
    gradle(":app:testDebugUnitTest", ":app:lintDebug", ":app:assembleDebug", ":app:assembleDebugAndroidTest");
    if (Bun.argv[3] === "device") {
      const command = deviceCommand();
      const outputs = join(".dev", "gradle", "app", "outputs", "apk");
      run([...command, "install", "-r", join(outputs, "debug", "app-debug.apk")]);
      run([...command, "install", "-r", join(outputs, "androidTest", "debug", "app-debug-androidTest.apk")]);
      const test = Bun.spawnSync([...command, "shell", "am", "instrument", "-w",
        "de.tenkayro.usbcam.debug.test/androidx.test.runner.AndroidJUnitRunner"], { env, stderr: "inherit" });
      const report = test.stdout.toString();
      console.log(report.trim());
      if (test.exitCode !== 0 || !/^OK \(\d+ tests?\)\s*$/m.test(report)) process.exit(1);
    }
    break;
  default: throw Error("Unbekannter Befehl");
}

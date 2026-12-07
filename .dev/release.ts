import { createHash } from "node:crypto";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import version from "../version.json";

type ReleaseTools = {
  root: string;
  buildTools: string;
  java: string;
  keytool: string;
  executable: (name: string) => string;
  env: NodeJS.ProcessEnv;
  keystore: string;
  properties: string;
  build: () => void;
};

function spawn(command: string[], env: NodeJS.ProcessEnv) {
  return Bun.spawnSync(command, { env, stdin: "ignore", stdout: "pipe", stderr: "pipe" });
}

function checked(command: string[], env: NodeJS.ProcessEnv, message: string): string {
  const result = spawn(command, env);
  if (result.exitCode !== 0) {
    const details = result.stderr.toString().trim();
    throw Error(details ? message + "\n" + details : message);
  }
  return result.stdout.toString().trim();
}

function checkReleaseConfig() {
  const stable = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;
  if (!stable.test(version.versionName) || !Number.isInteger(version.versionCode) ||
      version.versionCode < 1 || version.versionCode > 2_100_000_000) {
    throw Error("version.json benötigt eine stabile Version im Format X.Y.Z und einen gültigen Android-VersionCode.");
  }
}

function githubPreflight(env: NodeJS.ProcessEnv) {
  const gh = Bun.which("gh");
  if (!gh) throw Error("GitHub CLI (gh) wurde im PATH nicht gefunden.");
  if (spawn([gh, "auth", "status", "--hostname", "github.com"], env).exitCode !== 0) {
    throw Error("GitHub CLI ist nicht angemeldet. Führe gh auth login --hostname github.com aus.");
  }
  const repo = version.repository;
  const result = spawn([gh, "repo", "view", "github.com/" + repo, "--json", "visibility,viewerPermission"], env);
  if (result.exitCode !== 0) {
    const details = result.stderr.toString().trim();
    throw Error("Das GitHub-Repository " + repo + " ist noch nicht verfügbar oder für dieses Konto nicht zugänglich." +
      (details ? "\n" + details : ""));
  }
  const permissions = JSON.parse(result.stdout.toString());
  if (permissions.visibility !== "PUBLIC") throw Error("Der integrierte Updater benötigt ein öffentliches GitHub-Repository.");
  if (!["ADMIN", "MAINTAIN", "WRITE"].includes(permissions.viewerPermission)) {
    throw Error("Das GitHub-Konto hat keine Schreibberechtigung auf " + repo + ".");
  }

  const tag = "v" + version.versionName;
  const tags = checked([gh, "api", "--hostname", "github.com", "--paginate",
    "repos/" + repo + "/releases?per_page=100", "--jq", ".[].tag_name"], env, "GitHub-Releases konnten nicht geprüft werden.");
  if (tags.split(/\r?\n/).includes(tag)) throw Error("Für " + tag + " existiert bereits ein Release oder Entwurf.");

  const git = Bun.which("git");
  if (!git) throw Error("Git wurde im PATH nicht gefunden.");
  const commit = checked([git, "rev-parse", "--verify", "HEAD"], env, "Für einen Release muss das Projekt in Git vorliegen.");
  const ignoredFiles = checked([git, "ls-files", "--cached", "--ignored", "--exclude-standard"],
    env, "Git-Ignore-Regeln konnten nicht geprüft werden.");
  if (ignoredFiles) {
    throw Error("Git verfolgt Dateien, die laut Ignore-Regeln lokal bleiben sollen. Prüfe git ls-files -ci --exclude-standard.");
  }
  if (checked([git, "status", "--porcelain"], env, "Git-Arbeitsstand konnte nicht geprüft werden.")) {
    throw Error("Vor der Veröffentlichung alle Änderungen committen und nach " + repo + " pushen.");
  }
  checked([gh, "api", "--hostname", "github.com", "repos/" + repo + "/commits/" + commit, "--jq", ".sha"],
    env, "Der lokale Commit ist auf GitHub nicht erreichbar. Pushe zuerst den aktuellen Stand.");

  const ref = spawn([gh, "api", "--hostname", "github.com", "repos/" + repo + "/git/ref/tags/" + tag], env);
  if (ref.exitCode === 0) throw Error("Das Git-Tag " + tag + " existiert bereits. Prüfe den Tag oder erhöhe die Version.");
  if (!/HTTP 404/.test(ref.stderr.toString())) {
    throw Error("Das Git-Tag konnte nicht zuverlässig geprüft werden. " + ref.stderr.toString().trim());
  }
  return { gh, repo, commit, tag };
}

function verifyApk(tools: ReleaseTools, apk: string) {
  const badging = checked([join(tools.buildTools, tools.executable("aapt2")), "dump", "badging", apk],
    tools.env, "APK-Metadaten konnten nicht gelesen werden.");
  const actual = badging.match(/^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'/m);
  if (!actual || actual[1] !== version.applicationId || actual[2] !== String(version.versionCode) ||
      actual[3] !== version.versionName) throw Error("Paketname oder Version der APK stimmen nicht mit version.json überein.");

  checked([join(tools.buildTools, tools.executable("zipalign")), "-c", "-P", "16", "4", apk],
    tools.env, "APK ist nicht korrekt ausgerichtet.");
  const signature = checked([tools.java, "-jar", join(tools.buildTools, "lib", "apksigner.jar"),
    "verify", "--print-certs", apk], tools.env, "Die APK-Signatur konnte nicht verifiziert werden.");
  const password = readFileSync(tools.properties, "utf8").match(/^password=(\S+)\s*$/m)?.[1];
  if (!password) throw Error("Das Passwort für den Release-Schlüssel fehlt in release.properties.");
  const cert = spawn([tools.keytool, "-exportcert", "-keystore", tools.keystore, "-alias", "usbcam",
    "-storepass:env", "USBCAM_KEY_PASSWORD"], { ...tools.env, USBCAM_KEY_PASSWORD: password });
  if (cert.exitCode !== 0) throw Error("Das Zertifikat des gespeicherten Release-Schlüssels konnte nicht gelesen werden.");
  const expected = createHash("sha256").update(cert.stdout).digest("hex");
  const signers = [...signature.matchAll(/certificate SHA-256 digest: ([0-9a-f]{64})/gi)].map(match => match[1].toLowerCase());
  if (signers.length === 0 || signers.some(signer => signer !== expected)) {
    throw Error("Die APK wurde nicht mit dem lokalen USBCam-Release-Schlüssel signiert.");
  }
}

export function release(tools: ReleaseTools, verifyOnly: boolean) {
  checkReleaseConfig();
  const env = { ...tools.env, GH_PROMPT_DISABLED: "1", GIT_TERMINAL_PROMPT: "0" };
  const publish = verifyOnly ? null : githubPreflight(env);
  if (!existsSync(tools.keystore) || !existsSync(tools.properties)) {
    throw Error("Der lokale Release-Schlüssel fehlt. Stelle .dev/signing wieder her oder verwende bei der Ersteinrichtung bun run setup.");
  }
  const notes = join(tools.root, "CHANGELOG.md");
  if (!existsSync(notes) || !readFileSync(notes, "utf8").trim()) throw Error("CHANGELOG.md benötigt Release-Notizen.");

  tools.build();
  const apk = join(tools.root, ".dev", "build", version.asset);
  verifyApk(tools, apk);
  const checksum = apk + ".sha256";
  const hash = createHash("sha256").update(readFileSync(apk)).digest("hex");
  writeFileSync(checksum, hash + "  " + version.asset + "\n");
  console.log("APK und Signatur geprüft. SHA-256: " + hash);
  if (!publish) return;

  const { gh, repo, tag, commit } = publish;
  const remote = ["--repo", "github.com/" + repo];
  const draft = checked([gh, "release", "create", tag, ...remote, "--draft", "--target", commit,
    "--title", "USBCam " + version.versionName, "--notes-file", notes],
    env, "Der GitHub-Release-Entwurf konnte nicht erstellt werden.");
  checked([gh, "release", "upload", tag, apk, checksum, ...remote], env,
    "Upload fehlgeschlagen. Der Release bleibt als Entwurf erhalten: " + draft);
  checked([gh, "release", "edit", tag, ...remote, "--draft=false", "--latest"], env,
    "Veröffentlichung fehlgeschlagen. Prüfe den Entwurf: " + draft);
  console.log(checked([gh, "release", "view", tag, ...remote, "--json", "url", "--jq", ".url"], env,
    "Release wurde veröffentlicht, der Link konnte nicht gelesen werden."));
}

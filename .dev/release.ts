import { createHash } from "node:crypto";
import { existsSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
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
  build: (destination: string) => void;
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

type ReleaseVersion = Pick<typeof version, "versionName" | "versionCode">;

function checkReleaseConfig(current: ReleaseVersion) {
  const stable = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;
  if (!stable.test(current.versionName) ||
      current.versionName.split(".").some(part => Number(part) > 2_147_483_647) ||
      !Number.isInteger(current.versionCode) || current.versionCode < 1 || current.versionCode > 2_100_000_000) {
    throw Error("version.json benötigt eine stabile Version im Format X.Y.Z und einen gültigen Android-VersionCode.");
  }
}

function nextPatchVersion(current: ReleaseVersion): ReleaseVersion {
  const [major, minor, patch] = current.versionName.split(".").map(Number);
  const next = { versionName: [major, minor, patch + 1].join("."), versionCode: current.versionCode + 1 };
  checkReleaseConfig(next);
  return next;
}

function githubPreflight(env: NodeJS.ProcessEnv, tag: string) {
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
  const branch = checked([git, "symbolic-ref", "--short", "HEAD"], env, "Wechsle vor dem Release auf einen Git-Branch.");
  const branchRef = "refs/heads/" + branch;
  const pushUrl = checked([git, "remote", "get-url", "--push", "origin"], env, "Git-Remote origin fehlt.");
  const urls = ["https://github.com/" + repo, "git@github.com:" + repo, "ssh://git@github.com/" + repo];
  if (!urls.some(url => url.toLowerCase() === pushUrl.replace(/\/+$/, "").replace(/\.git$/i, "").toLowerCase())) {
    throw Error("Der Push-Remote origin muss auf " + repo + " zeigen.");
  }
  const remoteCommit = checked([git, "ls-remote", "--exit-code", pushUrl, branchRef], env,
    "Der Branch " + branch + " muss auf GitHub vorhanden sein.");
  if (remoteCommit !== commit + "\t" + branchRef) {
    throw Error("Lokaler Branch und GitHub-Branch unterscheiden sich. Synchronisiere zuerst " + branch + ".");
  }

  const ref = spawn([gh, "api", "--hostname", "github.com", "repos/" + repo + "/git/ref/tags/" + tag], env);
  if (ref.exitCode === 0) throw Error("Das Git-Tag " + tag + " existiert bereits. Prüfe den Tag oder erhöhe die Version.");
  if (!/HTTP 404/.test(ref.stderr.toString())) {
    throw Error("Das Git-Tag konnte nicht zuverlässig geprüft werden. " + ref.stderr.toString().trim());
  }
  return { gh, repo, git, commit, branchRef, pushUrl };
}

function verifyApk(tools: ReleaseTools, apk: string, expectedVersion: ReleaseVersion) {
  const badging = checked([join(tools.buildTools, tools.executable("aapt2")), "dump", "badging", apk],
    tools.env, "APK-Metadaten konnten nicht gelesen werden.");
  const actual = badging.match(/^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'/m);
  const expectedPackage = version.applicationId + " " + expectedVersion.versionName + " (" + expectedVersion.versionCode + ")";
  if (!actual || actual[1] !== version.applicationId || actual[2] !== String(expectedVersion.versionCode) ||
      actual[3] !== expectedVersion.versionName) {
    const actualPackage = actual ? actual[1] + " " + actual[3] + " (" + actual[2] + ")" : "keine lesbaren Paketdaten";
    throw Error("APK erwartet " + expectedPackage + ", gefunden " + actualPackage + ".");
  }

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
  checkReleaseConfig(version);
  const expectedVersion = verifyOnly ? version : nextPatchVersion(version);
  const tag = "v" + expectedVersion.versionName;
  const env = { ...tools.env, GH_PROMPT_DISABLED: "1", GIT_TERMINAL_PROMPT: "0" };
  if (!existsSync(tools.keystore) || !existsSync(tools.properties)) {
    throw Error("Der lokale Release-Schlüssel fehlt. Stelle .dev/signing wieder her oder verwende bei der Ersteinrichtung bun run setup.");
  }
  const notes = join(tools.root, "CHANGELOG.md");
  if (!existsSync(notes) || !readFileSync(notes, "utf8").trim()) throw Error("CHANGELOG.md benötigt Release-Notizen.");

  const versionFile = join(tools.root, "version.json");
  const original = readFileSync(versionFile, "utf8");
  const publish = verifyOnly ? null : githubPreflight(env, tag);
  const bumped = JSON.stringify({ ...version, ...expectedVersion }, null, 2) + "\n";
  const apk = join(tools.root, ".dev", "build", version.asset);
  const checksum = apk + ".sha256";
  const stagedApk = join(tools.root, ".dev", "build", ".release-" + process.pid + ".apk");
  let releaseCommit: string | undefined;
  let wroteVersion = false;
  try {
    if (publish) {
      if (readFileSync(versionFile, "utf8") !== original) throw Error("version.json wurde während der Vorprüfung geändert.");
      writeFileSync(versionFile, bumped);
      wroteVersion = true;
      console.log("Release " + tag + " mit versionCode " + expectedVersion.versionCode);
    }
    tools.build(stagedApk);
    verifyApk(tools, stagedApk, expectedVersion);
    const hash = createHash("sha256").update(readFileSync(stagedApk)).digest("hex");

    if (publish) releaseCommit = pushVersion(publish, env, versionFile, bumped, tag);
    renameSync(stagedApk, apk);
    writeFileSync(checksum, hash + "  " + version.asset + "\n");
    console.log(apk);
    console.log("APK und Signatur geprüft. SHA-256: " + hash);
  } finally {
    rmSync(stagedApk, { force: true });
    if (publish && wroteVersion && !releaseCommit &&
        spawn([publish.git, "rev-parse", "HEAD"], env).stdout.toString().trim() === publish.commit &&
        existsSync(versionFile) && readFileSync(versionFile, "utf8") === bumped) {
      writeFileSync(versionFile, original);
    }
  }

  if (!publish || !releaseCommit) return;
  const { gh, repo } = publish;
  const remote = ["--repo", "github.com/" + repo];
  const draft = checked([gh, "release", "create", tag, ...remote, "--draft", "--target", releaseCommit,
    "--title", "USBCam " + expectedVersion.versionName, "--notes-file", notes],
    env, "Der GitHub-Release-Entwurf konnte nicht erstellt werden.");
  checked([gh, "release", "upload", tag, apk, checksum, ...remote], env,
    "Upload fehlgeschlagen. Der Release bleibt als Entwurf erhalten: " + draft);
  checked([gh, "release", "edit", tag, ...remote, "--draft=false", "--latest"], env,
    "Veröffentlichung fehlgeschlagen. Prüfe den Entwurf: " + draft);
  console.log(checked([gh, "release", "view", tag, ...remote, "--json", "url", "--jq", ".url"], env,
    "Release wurde veröffentlicht, der Link konnte nicht gelesen werden."));
}

function pushVersion(publish: ReturnType<typeof githubPreflight>, env: NodeJS.ProcessEnv,
  versionFile: string, bumped: string, tag: string) {
  const { git, commit, branchRef, pushUrl } = publish;
  if (checked([git, "symbolic-ref", "HEAD"], env, "Git-Branch konnte nicht geprüft werden.") !== branchRef ||
      checked([git, "rev-parse", "HEAD"], env, "Git-Commit konnte nicht geprüft werden.") !== commit ||
      checked([git, "status", "--porcelain"], env, "Git-Arbeitsstand konnte nicht geprüft werden.") !== "M version.json" ||
      readFileSync(versionFile, "utf8") !== bumped) {
    throw Error("Der Git-Arbeitsstand hat sich während des Builds geändert.");
  }
  checked([git, "commit", "--only", "-m", "Release " + tag, "--", "version.json"], env,
    "Die neue Version konnte nicht committed werden.");
  const releaseCommit = checked([git, "rev-parse", "HEAD"], env, "Release-Commit konnte nicht gelesen werden.");
  checked([git, "push", pushUrl, releaseCommit + ":" + branchRef], env,
    "Der Versionscommit ist lokal gespeichert. Der Push nach GitHub ist fehlgeschlagen.");
  return releaseCommit;
}

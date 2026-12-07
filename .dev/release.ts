import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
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
  checkReleaseFiles(git, env);
  const branch = checked([git, "symbolic-ref", "--short", "HEAD"], env, "Wechsle vor dem Release auf einen Git-Branch.");
  const branchRef = "refs/heads/" + branch;
  const pushUrl = checked([git, "remote", "get-url", "--push", "origin"], env, "Git-Remote origin fehlt.");
  const urls = ["https://github.com/" + repo, "git@github.com:" + repo, "ssh://git@github.com/" + repo];
  if (!urls.some(url => url.toLowerCase() === pushUrl.replace(/\/+$/, "").replace(/\.git$/i, "").toLowerCase())) {
    throw Error("Der Push-Remote origin muss auf " + repo + " zeigen.");
  }
  const remoteCommit = checked([git, "ls-remote", "--exit-code", pushUrl, branchRef], env,
    "Der Branch " + branch + " muss auf GitHub vorhanden sein.");
  const remoteHead = remoteCommit.split("\t")[0];
  if (remoteHead !== commit &&
      spawn([git, "merge-base", "--is-ancestor", remoteHead, commit], env).exitCode !== 0) {
    throw Error("Der lokale Branch enthält nicht den aktuellen GitHub-Stand. Synchronisiere zuerst " + branch + ".");
  }

  const ref = spawn([gh, "api", "--hostname", "github.com", "repos/" + repo + "/git/ref/tags/" + tag], env);
  if (ref.exitCode === 0) throw Error("Das Git-Tag " + tag + " existiert bereits. Prüfe den Tag oder erhöhe die Version.");
  if (!/HTTP 404/.test(ref.stderr.toString())) {
    throw Error("Das Git-Tag konnte nicht zuverlässig geprüft werden. " + ref.stderr.toString().trim());
  }
  return { gh, repo, git, commit, branchRef, pushUrl };
}

function checkReleaseFiles(git: string, env: NodeJS.ProcessEnv) {
  const ignoredFiles = checked([git, "ls-files", "--cached", "--ignored", "--exclude-standard"],
    env, "Git-Ignore-Regeln konnten nicht geprüft werden.");
  if (ignoredFiles) {
    throw Error("Git verfolgt Dateien, die laut Ignore-Regeln lokal bleiben sollen. Prüfe git ls-files -ci --exclude-standard.");
  }
  const credentials = checked([git, "ls-files", "--cached", "--others", "--exclude-standard", "--",
    ".dev/signing", ".env", ".env.*", "*/.env", "*/.env.*",
    "*.p12", "*.pfx", "*.pkcs12", "*.pk8", "*.jks", "*.keystore", "*.pem", "*.key",
    "release.properties", "signing.properties", "keystore.properties", "key.properties"],
    env, "Lokale Zugangsdaten konnten nicht geprüft werden.");
  if (credentials) throw Error("Der Release enthält lokale Zugangsdaten oder Schlüsseldateien.");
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
  const versionFile = join(tools.root, "version.json");
  const original = readFileSync(versionFile, "utf8");
  const publish = verifyOnly ? null : githubPreflight(env, tag);
  const bumped = JSON.stringify({ ...version, ...expectedVersion }, null, 2) + "\n";
  const apk = join(tools.root, ".dev", "build", version.asset);
  const checksum = apk + ".sha256";
  const stagedApk = join(tools.root, ".dev", "build", ".release-" + process.pid + ".apk");
  let releaseCommit: string | undefined;
  let wroteVersion = false;
  const indexDir = join(tools.root, ".dev", "cache");
  const indexFile = join(indexDir, "release-index-" + process.pid);
  const snapshotEnv = { ...env, GIT_INDEX_FILE: indexFile };
  let originalTree: string | undefined;
  let releaseTree: string | undefined;
  let stagedRelease = false;
  try {
    if (publish) {
      if (readFileSync(versionFile, "utf8") !== original) throw Error("version.json wurde während der Vorprüfung geändert.");
      writeFileSync(versionFile, bumped);
      wroteVersion = true;
      console.log("Release " + tag + " mit versionCode " + expectedVersion.versionCode);
      mkdirSync(indexDir, { recursive: true });
      originalTree = checked([publish.git, "write-tree"], env, "Der Git-Index konnte nicht gelesen werden.");
      checked([publish.git, "read-tree", originalTree], snapshotEnv, "Temporärer Git-Index konnte nicht vorbereitet werden.");
      releaseTree = snapshotRelease(publish.git, snapshotEnv);
    }
    tools.build(stagedApk);
    verifyApk(tools, stagedApk, expectedVersion);
    const hash = createHash("sha256").update(readFileSync(stagedApk)).digest("hex");

    if (publish && originalTree && releaseTree) {
      const { git, commit, branchRef, pushUrl } = publish;
      if (checked([git, "symbolic-ref", "HEAD"], env, "Git-Branch konnte nicht geprüft werden.") !== branchRef ||
          checked([git, "rev-parse", "HEAD"], env, "Git-Commit konnte nicht geprüft werden.") !== commit ||
          checked([git, "write-tree"], env, "Git-Index konnte nicht geprüft werden.") !== originalTree ||
          snapshotRelease(git, snapshotEnv) !== releaseTree) {
        throw Error("Der Git-Arbeitsstand hat sich während des Builds geändert.");
      }
      checked([git, "read-tree", releaseTree], env, "Release-Änderungen konnten nicht in den Git-Index übernommen werden.");
      stagedRelease = true;
      checked([git, "commit", "-m", "Release " + tag], env, "Die Release-Änderungen konnten nicht committed werden.");
      releaseCommit = checked([git, "rev-parse", "HEAD"], env, "Release-Commit konnte nicht gelesen werden.");
      if (checked([git, "rev-parse", releaseCommit + "^{tree}"], env, "Release-Commit konnte nicht geprüft werden.") !== releaseTree) {
        throw Error("Der Git-Commit weicht vom geprüften APK-Arbeitsstand ab.");
      }
      checked([git, "push", pushUrl, releaseCommit + ":" + branchRef], env,
        "Der Release-Commit ist lokal gespeichert. Der Push nach GitHub ist fehlgeschlagen.");
    }
    renameSync(stagedApk, apk);
    writeFileSync(checksum, hash + "  " + version.asset + "\n");
    console.log(apk);
    console.log("APK und Signatur geprüft. SHA-256: " + hash);
  } finally {
    rmSync(stagedApk, { force: true });
    rmSync(indexFile, { force: true });
    if (publish && wroteVersion && !releaseCommit &&
        spawn([publish.git, "rev-parse", "HEAD"], env).stdout.toString().trim() === publish.commit) {
      if (existsSync(versionFile) && readFileSync(versionFile, "utf8") === bumped) writeFileSync(versionFile, original);
      if (stagedRelease && originalTree &&
          spawn([publish.git, "write-tree"], env).stdout.toString().trim() === releaseTree) {
        checked([publish.git, "read-tree", originalTree], env, "Der ursprüngliche Git-Index konnte nicht wiederhergestellt werden.");
      }
    }
  }

  if (!publish || !releaseCommit) return;
  const { gh, repo } = publish;
  const remote = ["--repo", "github.com/" + repo];
  const draft = checked([gh, "api", "--hostname", "github.com", "--method", "POST", "repos/" + repo + "/releases",
    "-f", "tag_name=" + tag, "-f", "target_commitish=" + releaseCommit,
    "-f", "name=USBCam " + expectedVersion.versionName, "-F", "draft=true", "--jq", ".html_url"],
    env, "Der GitHub-Release-Entwurf konnte nicht erstellt werden.");
  checked([gh, "release", "upload", tag, apk, checksum, ...remote], env,
    "Upload fehlgeschlagen. Der Release bleibt als Entwurf erhalten: " + draft);
  checked([gh, "release", "edit", tag, ...remote, "--draft=false", "--latest"], env,
    "Veröffentlichung fehlgeschlagen. Prüfe den Entwurf: " + draft);
  console.log(checked([gh, "release", "view", tag, ...remote, "--json", "url", "--jq", ".url"], env,
    "Release wurde veröffentlicht, der Link konnte nicht gelesen werden."));
}

function snapshotRelease(git: string, env: NodeJS.ProcessEnv) {
  checkReleaseFiles(git, env);
  checked([git, "add", "--all"], env, "Projektänderungen konnten nicht für den Release vorgemerkt werden.");
  checkReleaseFiles(git, env);
  return checked([git, "write-tree"], env, "Release-Arbeitsstand konnte nicht festgehalten werden.");
}

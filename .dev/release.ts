import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, statSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import version from "../version.json";
import {
  banner,
  createWorkflow,
  formatBytes,
  runCommand,
  style,
  summary,
  uploadReleaseAsset,
  type StepContext,
} from "./ui";

export type ReleaseTools = {
  root: string;
  buildTools: string;
  java: string;
  keytool: string;
  executable: (name: string) => string;
  env: NodeJS.ProcessEnv;
  keystore: string;
  properties: string;
  checkToolchain: (ctx?: StepContext) => Promise<void>;
  build: (destination: string, ctx: StepContext) => Promise<void>;
};

async function tryRun(command: string[], env: NodeJS.ProcessEnv) {
  const proc = Bun.spawn(command, { env, stdin: "ignore", stdout: "pipe", stderr: "pipe" });
  const [stdout, stderr, exitCode] = await Promise.all([
    proc.stdout ? new Response(proc.stdout).text() : Promise.resolve(""),
    proc.stderr ? new Response(proc.stderr).text() : Promise.resolve(""),
    proc.exited,
  ]);
  return { stdout, stderr, exitCode };
}

async function checked(command: string[], env: NodeJS.ProcessEnv, message: string): Promise<string> {
  const result = await runCommand(command, {
    env,
    errorMessage: message,
    streamToConsole: false,
  });
  return result.stdout.trim();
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

async function checkReleaseFiles(git: string, env: NodeJS.ProcessEnv) {
  const [ignoredFiles, credentials] = await Promise.all([
    checked([git, "ls-files", "--cached", "--ignored", "--exclude-standard"],
      env, "Git-Ignore-Regeln konnten nicht geprüft werden."),
    checked([git, "ls-files", "--cached", "--others", "--exclude-standard", "--",
      ".dev/signing", ".env", ".env.*", "*/.env", "*/.env.*",
      "*.p12", "*.pfx", "*.pkcs12", "*.pk8", "*.jks", "*.keystore", "*.pem", "*.key",
      "release.properties", "signing.properties", "keystore.properties", "key.properties"],
      env, "Lokale Zugangsdaten konnten nicht geprüft werden."),
  ]);
  if (ignoredFiles) {
    throw Error("Git verfolgt Dateien, die laut Ignore-Regeln lokal bleiben sollen. Prüfe git ls-files -ci --exclude-standard.");
  }
  if (credentials) throw Error("Der Release enthält lokale Zugangsdaten oder Schlüsseldateien.");
}

async function githubPreflight(env: NodeJS.ProcessEnv, tag: string, ctx: StepContext) {
  const gh = Bun.which("gh");
  if (!gh) throw Error("GitHub CLI (gh) wurde im PATH nicht gefunden.");
  const git = Bun.which("git");
  if (!git) throw Error("Git wurde im PATH nicht gefunden.");

  const repo = version.repository;
  ctx.status("GitHub & Git parallel prüfen");

  const [authResult, repoResult, tagsResult, refResult, commit, branch, pushUrl] = await Promise.all([
    tryRun([gh, "auth", "status", "--hostname", "github.com"], env),
    tryRun([gh, "repo", "view", "github.com/" + repo, "--json", "visibility,viewerPermission"], env),
    tryRun([gh, "api", "--hostname", "github.com", "--paginate",
      "repos/" + repo + "/releases?per_page=100", "--jq", ".[].tag_name"], env),
    tryRun([gh, "api", "--hostname", "github.com", "repos/" + repo + "/git/ref/tags/" + tag], env),
    checked([git, "rev-parse", "--verify", "HEAD"], env, "Für einen Release muss das Projekt in Git vorliegen."),
    checked([git, "symbolic-ref", "--short", "HEAD"], env, "Wechsle vor dem Release auf einen Git-Branch."),
    checked([git, "remote", "get-url", "--push", "origin"], env, "Git-Remote origin fehlt."),
    checkReleaseFiles(git, env),
  ]);

  if (authResult.exitCode !== 0) {
    throw Error("GitHub CLI ist nicht angemeldet. Führe gh auth login --hostname github.com aus.");
  }
  if (repoResult.exitCode !== 0) {
    const details = repoResult.stderr.trim();
    throw Error("Das GitHub-Repository " + repo + " ist noch nicht verfügbar oder für dieses Konto nicht zugänglich." +
      (details ? "\n" + details : ""));
  }
  const permissions = JSON.parse(repoResult.stdout);
  if (permissions.visibility !== "PUBLIC") throw Error("Der integrierte Updater benötigt ein öffentliches GitHub-Repository.");
  if (!["ADMIN", "MAINTAIN", "WRITE"].includes(permissions.viewerPermission)) {
    throw Error("Das GitHub-Konto hat keine Schreibberechtigung auf " + repo + ".");
  }
  if (tagsResult.exitCode !== 0) throw Error("GitHub-Releases konnten nicht geprüft werden.");
  if (tagsResult.stdout.trim().split(/\r?\n/).includes(tag)) {
    throw Error("Für " + tag + " existiert bereits ein Release oder Entwurf.");
  }

  const branchRef = "refs/heads/" + branch;
  const urls = ["https://github.com/" + repo, "git@github.com:" + repo, "ssh://git@github.com/" + repo];
  if (!urls.some(url => url.toLowerCase() === pushUrl.replace(/\/+$/, "").replace(/\.git$/i, "").toLowerCase())) {
    throw Error("Der Push-Remote origin muss auf " + repo + " zeigen.");
  }

  if (refResult.exitCode === 0) throw Error("Das Git-Tag " + tag + " existiert bereits. Prüfe den Tag oder erhöhe die Version.");
  if (!/HTTP 404/.test(refResult.stderr)) {
    throw Error("Das Git-Tag konnte nicht zuverlässig geprüft werden. " + refResult.stderr.trim());
  }

  ctx.status(`Remote ${branch} synchronisieren`);
  const remoteCommit = await checked([git, "ls-remote", "--exit-code", pushUrl, branchRef], env,
    "Der Branch " + branch + " muss auf GitHub vorhanden sein.");
  const remoteHead = remoteCommit.split("\t")[0];
  if (remoteHead !== commit &&
      (await tryRun([git, "merge-base", "--is-ancestor", remoteHead, commit], env)).exitCode !== 0) {
    throw Error("Der lokale Branch enthält nicht den aktuellen GitHub-Stand. Synchronisiere zuerst " + branch + ".");
  }

  ctx.note(`${branch} · ${commit.slice(0, 7)}`);
  return { gh, repo, git, commit, branchRef, pushUrl };
}

async function verifyApk(tools: ReleaseTools, apk: string, expectedVersion: ReleaseVersion, ctx: StepContext): Promise<string> {
  ctx.status("Metadaten, Alignment, Signatur & Hash");
  const password = readFileSync(tools.properties, "utf8").match(/^password=(\S+)\s*$/m)?.[1];
  if (!password) throw Error("Das Passwort für den Release-Schlüssel fehlt in release.properties.");

  const exportCert = async (): Promise<Uint8Array> => {
    const proc = Bun.spawn([tools.keytool, "-exportcert", "-keystore", tools.keystore, "-alias", "usbcam",
      "-storepass:env", "USBCAM_KEY_PASSWORD"], {
      env: { ...tools.env, USBCAM_KEY_PASSWORD: password },
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
    });
    const [certBuf, exitCode] = await Promise.all([
      proc.stdout ? new Response(proc.stdout).arrayBuffer() : Promise.resolve(new ArrayBuffer(0)),
      proc.exited,
    ]);
    if (exitCode !== 0) throw Error("Das Zertifikat des gespeicherten Release-Schlüssels konnte nicht gelesen werden.");
    return new Uint8Array(certBuf);
  };

  const hashPromise = Bun.file(apk).arrayBuffer()
    .then(buf => createHash("sha256").update(new Uint8Array(buf)).digest("hex"));

  const [badging, , signature, certBytes, hash] = await Promise.all([
    checked([join(tools.buildTools, tools.executable("aapt2")), "dump", "badging", apk],
      tools.env, "APK-Metadaten konnten nicht gelesen werden."),
    checked([join(tools.buildTools, tools.executable("zipalign")), "-c", "-P", "16", "4", apk],
      tools.env, "APK ist nicht korrekt ausgerichtet."),
    checked([tools.java, "-jar", join(tools.buildTools, "lib", "apksigner.jar"),
      "verify", "--print-certs", apk], tools.env, "Die APK-Signatur konnte nicht verifiziert werden."),
    exportCert(),
    hashPromise,
  ]);

  const actual = badging.match(/^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'/m);
  const expectedPackage = version.applicationId + " " + expectedVersion.versionName + " (" + expectedVersion.versionCode + ")";
  if (!actual || actual[1] !== version.applicationId || actual[2] !== String(expectedVersion.versionCode) ||
      actual[3] !== expectedVersion.versionName) {
    const actualPackage = actual ? actual[1] + " " + actual[3] + " (" + actual[2] + ")" : "keine lesbaren Paketdaten";
    throw Error("APK erwartet " + expectedPackage + ", gefunden " + actualPackage + ".");
  }

  const expected = createHash("sha256").update(certBytes).digest("hex");
  const signers = [...signature.matchAll(/certificate SHA-256 digest: ([0-9a-f]{64})/gi)].map(match => match[1].toLowerCase());
  if (signers.length === 0 || signers.some(signer => signer !== expected)) {
    throw Error("Die APK wurde nicht mit dem lokalen USBCam-Release-Schlüssel signiert.");
  }
  ctx.note("16-KB + Signatur OK");
  return hash;
}

async function snapshotRelease(git: string, env: NodeJS.ProcessEnv) {
  await checkReleaseFiles(git, env);
  await checked([git, "add", "--all"], env, "Projektänderungen konnten nicht für den Release vorgemerkt werden.");
  await checkReleaseFiles(git, env);
  return await checked([git, "write-tree"], env, "Release-Arbeitsstand konnte nicht festgehalten werden.");
}

export async function release(tools: ReleaseTools, verifyOnly: boolean) {
  checkReleaseConfig(version);
  const expectedVersion = verifyOnly ? version : nextPatchVersion(version);
  const tag = "v" + expectedVersion.versionName;
  const env = { ...tools.env, GH_PROMPT_DISABLED: "1", GIT_TERMINAL_PROMPT: "0" };

  banner(
    verifyOnly ? "USBCam Release-Prüfung" : "USBCam Release",
    `${tag} (Code ${expectedVersion.versionCode})`,
  );

  const workflow = createWorkflow(verifyOnly ? 4 : 8);
  const versionFile = join(tools.root, "version.json");
  const original = readFileSync(versionFile, "utf8");
  const bumped = JSON.stringify({ ...version, ...expectedVersion }, null, 2) + "\n";
  const apk = join(tools.root, ".dev", "build", version.asset);
  const checksum = apk + ".sha256";
  const stagedApk = join(tools.root, ".dev", "build", ".release-" + process.pid + ".apk");
  const indexDir = join(tools.root, ".dev", "cache");
  const indexFile = join(indexDir, "release-index-" + process.pid);
  const snapshotEnv = { ...env, GIT_INDEX_FILE: indexFile };

  let publish: Awaited<ReturnType<typeof githubPreflight>> | null = null;
  let releaseCommit: string | undefined;
  let wroteVersion = false;
  let originalTree: string | undefined;
  let releaseTree: string | undefined;
  let stagedRelease = false;

  try {
    if (!verifyOnly) {
      publish = await workflow.step("Git & GitHub prüfen", ctx => githubPreflight(env, tag, ctx));
    }

    await workflow.step("Toolchain & Schlüssel prüfen", async ctx => {
      await tools.checkToolchain(ctx);
      if (!existsSync(tools.keystore) || !existsSync(tools.properties)) {
        throw Error("Der lokale Release-Schlüssel fehlt. Stelle .dev/signing wieder her oder verwende bei der Ersteinrichtung bun run setup.");
      }
      ctx.note("Bereit");
    });

    if (publish) {
      const pub = publish;
      await workflow.step("Version aktualisieren & Arbeitsstand sichern", async ctx => {
        if (readFileSync(versionFile, "utf8") !== original) throw Error("version.json wurde während der Vorprüfung geändert.");
        writeFileSync(versionFile, bumped);
        wroteVersion = true;
        mkdirSync(indexDir, { recursive: true });
        originalTree = await checked([pub.git, "write-tree"], env, "Der Git-Index konnte nicht gelesen werden.");
        await checked([pub.git, "read-tree", originalTree], snapshotEnv, "Temporärer Git-Index konnte nicht vorbereitet werden.");
        releaseTree = await snapshotRelease(pub.git, snapshotEnv);
        ctx.note(tag);
      });
    }

    await workflow.step("Release-APK bauen", async ctx => {
      await tools.build(stagedApk, ctx);
      const size = formatBytes(statSync(stagedApk).size);
      ctx.note(size);
    });

    const hash = await workflow.step("APK, Alignment & Signatur prüfen", ctx =>
      verifyApk(tools, stagedApk, expectedVersion, ctx));

    if (publish && originalTree && releaseTree) {
      const pub = publish;
      const expectedOriginalTree = originalTree;
      const expectedReleaseTree = releaseTree;
      await workflow.step("Release-Commit erstellen & pushen", async ctx => {
        const { git, commit, branchRef, pushUrl } = pub;
        ctx.status("Arbeitsstand prüfen");
        if (await checked([git, "symbolic-ref", "HEAD"], env, "Git-Branch konnte nicht geprüft werden.") !== branchRef ||
            await checked([git, "rev-parse", "HEAD"], env, "Git-Commit konnte nicht geprüft werden.") !== commit ||
            await checked([git, "write-tree"], env, "Git-Index konnte nicht geprüft werden.") !== expectedOriginalTree ||
            await snapshotRelease(git, snapshotEnv) !== expectedReleaseTree) {
          throw Error("Der Git-Arbeitsstand hat sich während des Builds geändert.");
        }
        ctx.status("Commit erstellen");
        await checked([git, "read-tree", expectedReleaseTree], env, "Release-Änderungen konnten nicht in den Git-Index übernommen werden.");
        stagedRelease = true;
        await checked([git, "commit", "-m", "Release " + tag], env, "Die Release-Änderungen konnten nicht committed werden.");
        const committed = await checked([git, "rev-parse", "HEAD"], env, "Release-Commit konnte nicht gelesen werden.");
        releaseCommit = committed;
        if (await checked([git, "rev-parse", committed + "^{tree}"], env, "Release-Commit konnte nicht geprüft werden.") !== expectedReleaseTree) {
          throw Error("Der Git-Commit weicht vom geprüften APK-Arbeitsstand ab.");
        }
        ctx.status("Nach GitHub pushen");
        await checked([git, "push", pushUrl, committed + ":" + branchRef], env,
          "Der Release-Commit ist lokal gespeichert. Der Push nach GitHub ist fehlgeschlagen.");
        ctx.note(committed.slice(0, 7));
      });
    }

    if (verifyOnly) {
      await workflow.step("Prüfsumme erstellen", ctx => {
        renameSync(stagedApk, apk);
        writeFileSync(checksum, hash + "  " + version.asset + "\n");
        ctx.note(hash.slice(0, 12));
      });
    } else if (publish && releaseCommit) {
      const pub = publish;
      const committed = releaseCommit;
      renameSync(stagedApk, apk);
      writeFileSync(checksum, hash + "  " + version.asset + "\n");

      const remote = ["--repo", "github.com/" + pub.repo];
      await workflow.step("GitHub-Release anlegen & Assets hochladen", async ctx => {
        ctx.status("Entwurf anlegen");
        const [draftRaw, tokenRes] = await Promise.all([
          checked([pub.gh, "api", "--hostname", "github.com", "--method", "POST",
            "repos/" + pub.repo + "/releases",
            "-f", "tag_name=" + tag, "-f", "target_commitish=" + committed,
            "-f", "name=USBCam " + expectedVersion.versionName, "-F", "draft=true"],
            env, "Der GitHub-Release-Entwurf konnte nicht erstellt werden."),
          tryRun([pub.gh, "auth", "token", "--hostname", "github.com"], env),
        ]);
        const draftData = JSON.parse(draftRaw) as { html_url: string; upload_url: string };
        const draftUrl = draftData.html_url;

        try {
          const token = tokenRes.exitCode === 0 ? tokenRes.stdout.trim() : "";
          const canStreamUpload = Boolean(token) && /^https:\/\/uploads\.github\.com\//.test(draftData.upload_url ?? "");
          if (canStreamUpload) {
            const noopCtx: StepContext = { status() {}, progress() {}, note() {} };
            await Promise.all([
              uploadReleaseAsset({
                uploadUrlTemplate: draftData.upload_url,
                filePath: apk,
                fileName: version.asset,
                contentType: "application/vnd.android.package-archive",
                token,
                ctx,
              }),
              uploadReleaseAsset({
                uploadUrlTemplate: draftData.upload_url,
                filePath: checksum,
                fileName: version.asset + ".sha256",
                contentType: "text/plain; charset=utf-8",
                token,
                ctx: noopCtx,
              }),
            ]);
          } else {
            ctx.status(version.asset);
            await runCommand([pub.gh, "release", "upload", tag, apk, checksum, ...remote], {
              env,
              errorMessage: "Upload fehlgeschlagen. Der Release bleibt als Entwurf erhalten: " + draftUrl,
            });
          }
          ctx.note(formatBytes(statSync(apk).size));
        } catch (uploadError) {
          const reason = uploadError instanceof Error ? uploadError.message : String(uploadError);
          throw Error(`Upload fehlgeschlagen. Der Release bleibt als Entwurf erhalten: ${draftUrl}\n${reason}`);
        }
      });

      const releaseUrl = await workflow.step("Release veröffentlichen", async ctx => {
        ctx.status("Entwurf freigeben");
        await checked([pub.gh, "release", "edit", tag, ...remote, "--draft=false", "--latest"], env,
          "Veröffentlichung fehlgeschlagen. Prüfe den Entwurf auf GitHub.");
        const url = await checked([pub.gh, "release", "view", tag, ...remote, "--json", "url", "--jq", ".url"], env,
          "Release wurde veröffentlicht, der Link konnte nicht gelesen werden.");
        ctx.note("Live");
        return url;
      });

      summary([
        ["Version", `${expectedVersion.versionName} (${expectedVersion.versionCode})`],
        ["Commit", style.dim(releaseCommit.slice(0, 7))],
        ["APK", apk],
        ["Größe", formatBytes(statSync(apk).size)],
        ["SHA-256", hash],
        ["Release", style.cyan(releaseUrl)],
      ], workflow.elapsedMs());
      return;
    }

    summary([
      ["Version", `${expectedVersion.versionName} (${expectedVersion.versionCode})`],
      ["APK", apk],
      ["Größe", formatBytes(statSync(apk).size)],
      ["SHA-256", hash],
    ], workflow.elapsedMs());
  } finally {
    rmSync(stagedApk, { force: true });
    rmSync(indexFile, { force: true });
    if (publish && wroteVersion && !releaseCommit &&
        (await tryRun([publish.git, "rev-parse", "HEAD"], env)).stdout.trim() === publish.commit) {
      if (existsSync(versionFile) && readFileSync(versionFile, "utf8") === bumped) writeFileSync(versionFile, original);
      if (stagedRelease && originalTree &&
          (await tryRun([publish.git, "write-tree"], env)).stdout.trim() === releaseTree) {
        await checked([publish.git, "read-tree", originalTree], env, "Der ursprüngliche Git-Index konnte nicht wiederhergestellt werden.");
      }
    }
  }
}

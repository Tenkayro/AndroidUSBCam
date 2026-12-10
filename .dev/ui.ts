import { readFileSync } from "node:fs";

const ANSI_PATTERN = /\x1b\[[0-9;]*m/g;
const SPINNER_FRAMES = ["⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"];
const JDK_NOISE_PATTERNS = [
  /^WARNING: A restricted method in java\.lang\.System has been called$/,
  /^WARNING: java\.lang\.System::load has been called by /,
  /^WARNING: Use --enable-native-access=ALL-UNNAMED /,
  /^WARNING: Restricted methods will be blocked in a future release /,
];

let verboseEnabled = process.env.VERBOSE === "1";
let cursorHidden = false;
let cleanupRegistered = false;

export function isInteractive(): boolean {
  return Boolean(process.stdout.isTTY) && !process.env.NO_COLOR && process.env.TERM !== "dumb";
}

export function setVerbose(enabled: boolean) {
  verboseEnabled = enabled;
}

export function isVerbose(): boolean {
  return verboseEnabled;
}

function colorize(code: string, text: string): string {
  return isInteractive() ? `\x1b[${code}m${text}\x1b[0m` : text;
}

export const style = {
  bold: (text: string) => colorize("1", text),
  dim: (text: string) => colorize("2", text),
  red: (text: string) => colorize("31", text),
  green: (text: string) => colorize("32", text),
  yellow: (text: string) => colorize("33", text),
  cyan: (text: string) => colorize("36", text),
};

function hideCursor() {
  if (!isInteractive() || cursorHidden) return;
  ensureCleanupHandlers();
  process.stdout.write("\x1b[?25l");
  cursorHidden = true;
}

export function showCursor() {
  if (!cursorHidden) return;
  process.stdout.write("\x1b[?25h");
  cursorHidden = false;
}

function ensureCleanupHandlers() {
  if (cleanupRegistered) return;
  cleanupRegistered = true;
  process.on("exit", showCursor);
  process.on("SIGINT", () => {
    showCursor();
    process.stdout.write("\n");
    process.exit(130);
  });
  process.on("SIGTERM", () => {
    showCursor();
    process.stdout.write("\n");
    process.exit(143);
  });
}

function visibleLength(text: string): number {
  return text.replace(ANSI_PATTERN, "").length;
}

function truncateAnsi(text: string, maxWidth: number): string {
  if (maxWidth <= 0) return "";
  if (visibleLength(text) <= maxWidth) return text;
  const target = Math.max(1, maxWidth - 1);
  let visible = 0;
  let out = "";
  let i = 0;
  let hasAnsi = false;
  while (i < text.length && visible < target) {
    if (text[i] === "\x1b" && text[i + 1] === "[") {
      const end = text.indexOf("m", i);
      if (end !== -1) {
        out += text.slice(i, end + 1);
        hasAnsi = true;
        i = end + 1;
        continue;
      }
    }
    out += text[i];
    visible++;
    i++;
  }
  return out + "…" + (hasAnsi ? "\x1b[0m" : "");
}

export function formatDuration(ms: number): string {
  const safe = Math.max(0, ms);
  if (safe < 10_000) return `${(safe / 1000).toFixed(1)}s`;
  const totalSeconds = Math.round(safe / 1000);
  if (totalSeconds < 60) return `${totalSeconds}s`;
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = totalSeconds % 60;
  return `${minutes}m ${String(seconds).padStart(2, "0")}s`;
}

export function formatBytes(bytes: number): string {
  const safe = Math.max(0, bytes);
  if (safe < 1024) return `${Math.round(safe)} B`;
  if (safe < 1024 * 1024) return `${(safe / 1024).toFixed(1)} KB`;
  return `${(safe / (1024 * 1024)).toFixed(2)} MB`;
}

export function renderBar(ratio: number, width = 16): string {
  const clamped = Math.max(0, Math.min(1, Number.isFinite(ratio) ? ratio : 0));
  const filled = Math.round(clamped * width);
  const empty = Math.max(0, width - filled);
  const bar = style.cyan("█".repeat(filled)) + style.dim("░".repeat(empty));
  const pct = `${String(Math.round(clamped * 100)).padStart(3)}%`;
  return `${bar} ${pct}`;
}

export function banner(title: string, subtitle?: string) {
  const header = subtitle ? `${style.bold(style.cyan(title))}  ${style.dim(subtitle)}` : style.bold(style.cyan(title));
  const lineWidth = Math.min(Math.max(visibleLength(header) + 2, 42), 68);
  console.log("");
  console.log(header);
  console.log(style.dim("─".repeat(lineWidth)));
}

export function summary(rows: Array<[string, string]>, totalMs?: number) {
  const labelWidth = rows.reduce((max, [label]) => Math.max(max, label.length), 0);
  console.log("");
  const heading = totalMs !== undefined
    ? `${style.green("✓")} ${style.bold("Fertig")} ${style.dim(`in ${formatDuration(totalMs)}`)}`
    : `${style.green("✓")} ${style.bold("Fertig")}`;
  console.log(heading);
  for (const [label, value] of rows) {
    console.log(`  ${style.dim(label.padEnd(labelWidth))}  ${value}`);
  }
  console.log("");
}

export function printError(error: unknown) {
  showCursor();
  console.error("");
  if (error instanceof CommandError) {
    console.error(`${style.red("✗ Fehler:")} ${error.message}`);
    if (error.outputTail) {
      console.error(style.dim("  ── Letzte Ausgabe ──"));
      for (const line of error.outputTail.split(/\r?\n/)) {
        console.error(`  ${style.dim(line)}`);
      }
    }
  } else {
    const message = error instanceof Error ? error.message : String(error);
    console.error(`${style.red("✗ Fehler:")} ${message}`);
  }
  console.error("");
}

export class CommandError extends Error {
  constructor(
    message: string,
    public readonly exitCode: number,
    public readonly outputTail?: string,
  ) {
    super(message);
    this.name = "CommandError";
  }
}

export interface StepContext {
  status: (detail: string) => void;
  progress: (ratio: number, detail?: string) => void;
  note: (text: string) => void;
}

export interface Workflow {
  step: <T>(label: string, run: (ctx: StepContext) => Promise<T> | T) => Promise<T>;
  elapsedMs: () => number;
}

export function createWorkflow(totalSteps: number): Workflow {
  const workflowStart = performance.now();
  let index = 0;

  return {
    elapsedMs: () => performance.now() - workflowStart,

    async step<T>(label: string, run: (ctx: StepContext) => Promise<T> | T): Promise<T> {
      index++;
      const stepTag = style.dim(`[${index}/${totalSteps}]`);
      const stepStart = performance.now();
      const live = isInteractive() && !isVerbose();

      let currentStatus = "";
      let currentRatio: number | null = null;
      let completionNote = "";
      let frame = 0;
      let lastNonTtyUpdate = 0;

      const renderActive = () => {
        const elapsed = style.dim(formatDuration(performance.now() - stepStart));
        const spinner = style.cyan(SPINNER_FRAMES[frame % SPINNER_FRAMES.length]);
        const parts = [`${spinner} ${stepTag} ${label}`];
        if (currentRatio !== null) parts.push(renderBar(currentRatio));
        if (currentStatus) parts.push(style.dim(currentStatus));
        parts.push(elapsed);
        const line = truncateAnsi(parts.join("  "), (process.stdout.columns || 80) - 2);
        process.stdout.write(`\r\x1b[2K${line}`);
      };

      const logProgressNonTty = () => {
        if (live || isVerbose()) return;
        const now = performance.now();
        if (now - lastNonTtyUpdate < 1500) return;
        lastNonTtyUpdate = now;
        const pct = currentRatio !== null ? ` ${Math.round(currentRatio * 100)}%` : "";
        const detail = currentStatus ? ` (${currentStatus})` : "";
        console.log(`  … ${label}${pct}${detail}`);
      };

      const ctx: StepContext = {
        status(detail: string) {
          currentStatus = detail;
          if (live) renderActive();
        },
        progress(ratio: number, detail?: string) {
          currentRatio = Math.max(0, Math.min(1, Number.isFinite(ratio) ? ratio : 0));
          if (detail !== undefined) currentStatus = detail;
          if (live) renderActive();
          else logProgressNonTty();
        },
        note(text: string) {
          completionNote = text;
        },
      };

      let timer: ReturnType<typeof setInterval> | undefined;
      if (live) {
        hideCursor();
        renderActive();
        timer = setInterval(() => {
          frame++;
          renderActive();
        }, 80);
      } else {
        console.log(`• [${index}/${totalSteps}] ${label}`);
      }

      try {
        const result = await run(ctx);
        if (timer) clearInterval(timer);
        const elapsed = formatDuration(performance.now() - stepStart);
        const suffix = completionNote ? ` ${style.dim(`(${completionNote})`)}` : "";
        const line = `${style.green("✓")} ${stepTag} ${label}${suffix}  ${style.dim(elapsed)}`;
        if (live) {
          process.stdout.write(`\r\x1b[2K${truncateAnsi(line, (process.stdout.columns || 80) - 2)}\n`);
          showCursor();
        } else {
          console.log(line);
        }
        return result;
      } catch (error) {
        if (timer) clearInterval(timer);
        const elapsed = formatDuration(performance.now() - stepStart);
        const line = `${style.red("✗")} ${stepTag} ${label}  ${style.dim(elapsed)}`;
        if (live) {
          process.stdout.write(`\r\x1b[2K${truncateAnsi(line, (process.stdout.columns || 80) - 2)}\n`);
          showCursor();
        } else {
          console.log(line);
        }
        throw error;
      }
    },
  };
}

export interface RunCommandOptions {
  env?: NodeJS.ProcessEnv;
  stdinBytes?: Uint8Array;
  onLine?: (line: string, stream: "stdout" | "stderr") => void;
  errorMessage?: string;
  streamToConsole?: boolean;
}

export interface RunCommandResult {
  stdout: string;
  stderr: string;
  exitCode: number;
}

function isJdkNoise(line: string): boolean {
  return JDK_NOISE_PATTERNS.some(pattern => pattern.test(line));
}

async function consumeStream(
  stream: ReadableStream<Uint8Array> | null,
  kind: "stdout" | "stderr",
  streamToConsole: boolean,
  onLine?: (line: string, stream: "stdout" | "stderr") => void,
): Promise<string> {
  if (!stream) return "";
  const reader = stream.getReader();
  const decoder = new TextDecoder();
  let full = "";
  let pending = "";

  const emitLine = (rawLine: string) => {
    const line = rawLine.replace(/\r$/, "");
    if (streamToConsole && line.length > 0 && !isJdkNoise(line)) {
      if (kind === "stderr") console.error(`  ${style.dim(line)}`);
      else console.log(`  ${style.dim(line)}`);
    }
    onLine?.(line, kind);
  };

  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    const text = decoder.decode(value, { stream: true });
    full += text;
    pending += text;
    let newlineIndex = pending.indexOf("\n");
    while (newlineIndex !== -1) {
      emitLine(pending.slice(0, newlineIndex));
      pending = pending.slice(newlineIndex + 1);
      newlineIndex = pending.indexOf("\n");
    }
  }
  const rest = decoder.decode();
  if (rest) {
    full += rest;
    pending += rest;
  }
  if (pending.length > 0) emitLine(pending);
  return full;
}

function buildOutputTail(stdout: string, stderr: string): string | undefined {
  const combined = [stderr, stdout]
    .join("\n")
    .split(/\r?\n/)
    .map(line => line.trimEnd())
    .filter(line => line.trim().length > 0 && !isJdkNoise(line.trim()));
  if (combined.length === 0) return undefined;
  return combined.slice(-35).join("\n");
}

export async function runCommand(
  command: string[],
  options: RunCommandOptions = {},
): Promise<RunCommandResult> {
  const streamToConsole = options.streamToConsole ?? isVerbose();
  const proc = Bun.spawn(command, {
    env: options.env,
    stdin: options.stdinBytes !== undefined ? "pipe" : "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });

  if (options.stdinBytes !== undefined && proc.stdin) {
    proc.stdin.write(options.stdinBytes);
    proc.stdin.end();
  }

  const [stdout, stderr, exitCode] = await Promise.all([
    consumeStream(proc.stdout, "stdout", streamToConsole, options.onLine),
    consumeStream(proc.stderr, "stderr", streamToConsole, options.onLine),
    proc.exited,
  ]);

  if (exitCode !== 0) {
    const detail = options.errorMessage ?? `Befehl fehlgeschlagen (Exitcode ${exitCode})`;
    throw new CommandError(detail, exitCode, buildOutputTail(stdout, stderr));
  }

  return { stdout, stderr, exitCode };
}

export async function runGradle(
  command: string[],
  env: NodeJS.ProcessEnv,
  ctx: StepContext,
  estimatedTasks: number,
  errorMessage: string,
): Promise<void> {
  const seenTasks = new Set<string>();
  let currentTask = "";

  await runCommand(command, {
    env,
    errorMessage,
    onLine(line) {
      const match = line.match(/^>\s*Task\s+:(\S+)/);
      if (match) {
        currentTask = `:${match[1]}`;
        seenTasks.add(currentTask);
        const ratio = Math.min(0.96, seenTasks.size / Math.max(estimatedTasks, 1));
        ctx.progress(ratio, currentTask);
      } else if (line.includes("Calculating task graph")) {
        ctx.status("Aufgaben werden ermittelt…");
      }
    },
  });

  ctx.progress(1, currentTask || undefined);
  if (seenTasks.size > 0) ctx.note(`${seenTasks.size} Tasks`);
}

export interface UploadReleaseAssetOptions {
  uploadUrlTemplate: string;
  filePath: string;
  fileName: string;
  contentType: string;
  token: string;
  ctx: StepContext;
}

export async function uploadReleaseAsset(options: UploadReleaseAssetOptions): Promise<void> {
  const baseUrl = options.uploadUrlTemplate.replace(/\{[^}]*\}$/, "");
  const parsed = new URL(baseUrl);
  if (parsed.protocol !== "https:" || parsed.hostname !== "uploads.github.com") {
    throw new Error(`Unerwartete GitHub-Upload-URL: ${parsed.origin}`);
  }
  parsed.searchParams.set("name", options.fileName);

  const bytes = new Uint8Array(readFileSync(options.filePath));
  const total = bytes.byteLength;
  const chunkSize = 65_536;
  let offset = 0;
  const startedAt = performance.now();

  options.ctx.progress(0, `${options.fileName} · 0 B / ${formatBytes(total)}`);

  const body = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (offset >= total) {
        controller.close();
        return;
      }
      const end = Math.min(offset + chunkSize, total);
      controller.enqueue(bytes.subarray(offset, end));
      offset = end;
      const elapsedSec = Math.max(0.05, (performance.now() - startedAt) / 1000);
      const speed = offset / elapsedSec;
      const ratio = total > 0 ? offset / total : 1;
      options.ctx.progress(
        ratio,
        `${options.fileName} · ${formatBytes(offset)} / ${formatBytes(total)} · ${formatBytes(speed)}/s`,
      );
    },
  });

  const response = await fetch(parsed.toString(), {
    method: "POST",
    headers: {
      Authorization: `Bearer ${options.token}`,
      Accept: "application/vnd.github+json",
      "X-GitHub-Api-Version": "2022-11-28",
      "Content-Type": options.contentType,
      "Content-Length": String(total),
    },
    body,
  });

  if (!response.ok) {
    const bodyText = (await response.text()).trim();
    throw new Error(
      `Asset-Upload für ${options.fileName} fehlgeschlagen (HTTP ${response.status})` +
      (bodyText ? `: ${bodyText.slice(0, 300)}` : ""),
    );
  }
}

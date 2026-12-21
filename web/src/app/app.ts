import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, signal } from '@angular/core';

interface Comparison { name: string; left: number; right: number; difference: number; explained: number; }
interface Exc {
  id: number; kind: string; amount: number; rows: string[]; explanation: string;
  paymentsDiff: number; bankDiff: number; feeDiff: number; resolvedBy: string | null; resolvedAt: string | null; note: string | null;
}
interface Run { id: number; label: string; createdAt: string; comparisons: Comparison[]; exceptions: Exc[]; }
interface RunSummary { id: number; label: string; createdAt: string; exceptions: number; open: number; }
interface Step { kind: string; move: number; count: number; open: number; from: number; to: number; }
interface Gap { names: string[]; totals: number[]; steps: Step[]; min: number; max: number; open: Exc[]; entries: number; adds: boolean; }

const LIMIT = 10 * 1024 * 1024;
const TOO_LARGE = 'a file is too large: each file may be 10MB and the three together 30MB';
const SIDES = [['Orders', 'Gateway payments'], ['Paid out', 'Bank credits'], ['Fees charged', 'Fees expected']];
const KINDS: Record<string, string> = {
  MISSING_ORDER: 'Payment with no order', MISSING_PAYMENT: 'Order with no payment', AMOUNT_MISMATCH: 'Order and payment differ',
  DUPLICATE_ORDER: 'Order counted twice', PAID_TWICE: 'Order paid twice', DUPLICATE_GATEWAY_ROW: 'Gateway line repeated',
  REFUND_ABOVE_PAYMENT: 'Refund above payment', WRONG_FEE: 'Wrong fee or GST', SHORT_SETTLEMENT: 'Bank paid another amount',
  LATE_UTR: 'UTR to confirm', SETTLEMENT_NOT_IN_BANK: 'Settlement not in bank', CARRIED_FORWARD: 'Negative balance carried forward',
  UNEXPLAINED_CREDIT: 'Bank credit nobody explains',
};

async function call<T>(url: string, init?: RequestInit): Promise<T> {
  let response: Response;
  try {
    response = await fetch(url, init);
  } catch {
    throw new Error('The server did not answer. Check that it is running (docker compose up) and try again.');
  }
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(body.error ?? `The server answered ${response.status}. Try again.`);
  return body as T;
}

@Component({ selector: 'app-root', imports: [NgTemplateOutlet], templateUrl: './app.html', styleUrl: './app.css' })
export class App {
  readonly sides = SIDES;
  readonly runs = signal<RunSummary[]>([]);
  readonly run = signal<Run | null>(null);
  readonly loading = signal(true);
  readonly error = signal('');
  readonly kind = signal('');
  readonly status = signal('all');
  readonly shownCount = signal(100);
  readonly ruling = signal<{ id: number; undo: boolean } | null>(null);
  readonly longNotes = signal<number[]>([]);
  readonly name = signal(localStorage.getItem('paisa-name') ?? '');

  readonly gaps = computed(() => (this.run() ? [0, 1, 2].map((i) => this.gap(this.run()!, i)) : []));
  readonly lookOnly = computed(() => (this.run()?.exceptions ?? []).filter((e) => this.moves(e).every((m) => m === 0)));
  readonly look = computed(() => [...new Set(this.lookOnly().map((e) => e.kind))].map((kind) => {
    const es = this.lookOnly().filter((e) => e.kind === kind);
    return { kind, move: 0, count: es.length, open: es.filter((e) => this.isOpen(e)).length, from: 0, to: 0 };
  }));
  readonly tally = computed(() => {
    const all = this.run()?.exceptions ?? [];
    const left = all.filter((e) => this.isOpen(e)).length;
    return { total: all.length, left, ruled: all.length - left, look: this.lookOnly().length };
  });
  readonly shown = computed(() => (this.run()?.exceptions ?? []).filter((e) =>
    (!this.kind() || e.kind === this.kind()) && (this.status() === 'all' || (this.status() === 'ruled') === !!e.resolvedAt)));
  /** Width of the widest figure: the money columns grow to hold it. */
  readonly digits = computed(() => {
    const r = this.run();
    if (!r) return '0rem';
    const figures = [...r.comparisons.flatMap((c) => [c.left, c.right]), ...r.exceptions.flatMap((e) => this.moves(e)), ...this.gaps().flatMap((g) => g.steps.map((s) => s.move))];
    return `${Math.max(...figures.map((f) => this.money(f, true).length)) * 0.6 + 1.1}rem`;
  });
  readonly refunds = computed(() => { const c = this.run()?.comparisons; return c ? c[0].right - c[2].left - c[1].left : 0; });

  constructor() {
    addEventListener('popstate', () => this.start());
    this.start();
  }

  /** Amounts in the engine's sentences, grouped the Indian way. */
  be(name: string) { return name === 'Paid out' ? 'is' : 'are'; }
  n(count: number) { return count.toLocaleString('en-IN'); }
  short(r: RunSummary) { return `${r.label.startsWith('Sample') ? 'Sample data' : 'Upload ' + r.id}, ${new Date(r.createdAt).toLocaleDateString('en-IN', { day: 'numeric', month: 'short' })} (${this.n(r.open)} left)`; }
  say(text: string) { return text.replace(/INR (\d+)(?:\.(\d+))?/g, (_, w, f) => `INR ${Number(w).toLocaleString('en-IN')}${f ? '.' + f : ''}`); }
  jump(event: Event) { event.preventDefault(); const h = document.getElementById('entries')!; h.focus(); h.scrollIntoView(); }
  label(kind: string) { return KINDS[kind] ?? kind; }
  moves(e: Exc) { return [-e.paymentsDiff, -e.bankDiff, -e.feeDiff].map((m) => m || 0); }
  isOpen(e: Exc) { return !e.resolvedAt; }
  when(iso: string) { return new Date(iso).toLocaleString('en-IN', { dateStyle: 'medium', timeStyle: 'short' }); }
  x(g: Gap, level: number) { return g.max === g.min ? 50 : 4 + ((level - g.min) / (g.max - g.min)) * 92; }

  money(paise: number, signed = false): string {
    const whole = Math.trunc(Math.abs(paise) / 100).toLocaleString('en-IN');
    const sign = paise < 0 ? '\u2212' : signed && paise > 0 ? '+' : '';
    return `${sign}${whole}.${String(Math.abs(paise) % 100).padStart(2, '0')}`;
  }

  /** Steps from one total to the next, one per kind of exception, sized by the engine's own differences. */
  private gap(run: Run, i: number): Gap {
    const c = run.comparisons[i];
    const byKind = new Map<string, Exc[]>();
    run.exceptions.filter((e) => this.moves(e)[i] !== 0).forEach((e) => byKind.set(e.kind, [...(byKind.get(e.kind) ?? []), e]));
    const sorted = [...byKind].map(([kind, es]) => ({ kind, es, move: es.reduce((s, e) => s + this.moves(e)[i], 0) }))
      .sort((a, b) => Math.abs(b.move) - Math.abs(a.move));
    let level = c.left;
    const steps = sorted.map(({ kind, es, move }) => ({ kind, move, count: es.length, open: es.filter((e) => this.isOpen(e)).length, from: level, to: (level += move) }));
    const levels = [c.left, ...steps.map((s) => s.to)];
    const open = run.exceptions.filter((e) => this.moves(e)[i] !== 0 && this.isOpen(e));
    return { names: SIDES[i], totals: [c.left, c.right], steps, min: Math.min(...levels), max: Math.max(...levels), open, entries: sorted.reduce((n, s) => n + s.es.length, 0), adds: level === c.right };
  }

  // The page address holds the run and the filter, so Back, reload and sharing work.
  private async start() {
    await this.guard(async () => {
      const q = new URLSearchParams(location.search);
      this.kind.set(q.get('kind') ?? '');
      this.status.set(q.get('status') ?? 'all');
      await this.refresh();
      if (!this.runs().length) await this.loadSample();
      else await this.open(Number(q.get('run')) || this.runs()[0].id, false);
    });
  }

  private go(replace = false) {
    const q = new URLSearchParams();
    if (this.run()) q.set('run', String(this.run()!.id));
    if (this.kind()) q.set('kind', this.kind());
    if (this.status() !== 'all') q.set('status', this.status());
    history[replace ? 'replaceState' : 'pushState'](null, '', `?${q}`);
    this.shownCount.set(100);
  }

  pick(kind: string) { this.kind.set(this.kind() === kind ? '' : kind); this.go(); }
  setStatus(status: string) { this.status.set(status); this.go(); }
  private unfilter() { this.kind.set(''); this.status.set('all'); this.ruling.set(null); }
  clear() { this.unfilter(); this.go(); }
  setName(value: string) { this.name.set(value); localStorage.setItem('paisa-name', value); }

  // A period someone picks starts unfiltered; one restored from the address keeps its filter.
  open(id: number, picked = true) {
    return this.guard(async () => {
      const run = await call<Run>(`/api/runs/${id}`);
      if (picked) this.unfilter();
      this.show(run);
      this.go(!picked);
    });
  }

  /** If the switch fails, the selector goes back to the period still on screen. */
  async choose(select: HTMLSelectElement) {
    await this.open(Number(select.value));
    select.value = String(this.run()?.id);
  }

  loadSample() { return this.guard(async () => { const run = await call<Run>('/api/runs/sample', { method: 'POST' }); this.unfilter(); this.show(run); await this.refresh(); this.go(true); }); }

  upload(event: Event, form: HTMLFormElement) {
    event.preventDefault();
    return this.guard(async () => {
      const body = new FormData(form);
      const sizes = [...body.values()].map((f) => (f as File).size);
      if (sizes.some((size) => size > LIMIT) || sizes.reduce((a, b) => a + b, 0) > 3 * LIMIT) throw new Error(TOO_LARGE);
      const run = await call<Run>('/api/runs', { method: 'POST', body });
      this.unfilter();
      this.show(run);
      await this.refresh();
      this.go();
    });
  }

  openRule(id: number, undo: boolean) {
    this.ruling.set(this.ruling()?.id === id ? null : { id, undo });
    setTimeout(() => document.querySelector<HTMLElement>(`form.rule ${!undo && this.name() ? 'textarea' : 'input'}`)?.focus());
  }

  undo(e: Exc) { return this.name() ? this.change(e, 'reopen', { by: this.name() }) : this.openRule(e.id, true); }

  send(event: Event, e: Exc) {
    event.preventDefault();
    const form = new FormData(event.target as HTMLFormElement);
    this.setName(String(form.get('who')).trim());
    return this.change(e, this.ruling()!.undo ? 'reopen' : 'resolve', { by: this.name(), note: String(form.get('note') ?? '') });
  }

  private change(e: Exc, action: string, body: object) {
    const place = this.shown().findIndex((x) => x.id === e.id);
    return this.guard(async () => {
      await call(`/api/exceptions/${e.id}/${action}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
      this.ruling.set(null);
      this.show(await call<Run>(`/api/runs/${this.run()!.id}`));
      await this.refresh();
      // If the entry has left the filtered list, focus moves to the one now in its place, or to the heading.
      const list = this.shown();
      const next = list.find((x) => x.id === e.id) ?? list[Math.min(place, list.length - 1)];
      setTimeout(() => document.getElementById(next ? 'act-' + next.id : 'entries')?.focus());
    });
  }

  toggleNote(id: number) { this.longNotes.set(this.longNotes().includes(id) ? this.longNotes().filter((n) => n !== id) : [...this.longNotes(), id]); }

  private show(run: Run) { this.run.set(run); }
  private async refresh() { this.runs.set(await call<RunSummary[]>('/api/runs')); }

  private async guard(work: () => Promise<unknown>) {
    this.error.set('');
    this.loading.set(true);
    try { await work(); } catch (e) { this.error.set((e as Error).message); }
    this.loading.set(false);
  }
}

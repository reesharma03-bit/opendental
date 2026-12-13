// Pure helpers behind the AI Assistant's answer tables (AssistantTable.tsx): which tables become a
// chart and how, which row is about which patient, and the CSV download.
import type { AssistantPatient } from './backendAssistant';

/** Categorical slots in fixed order (validated: lightness, chroma, colour-blind separation, contrast on white). */
const SERIES_COLORS = ['#315fe7', '#0d9488', '#d97706'];
const MAX_SERIES = SERIES_COLORS.length;

export function clean(cell: string): string {
  return cell.replace(/\*\*/g, '').replace(/`/g, '').trim();
}

/** "$1,234.50", "12%", "(40.00)" → numbers; anything else → null. */
export function toNumber(cell: string): number | null {
  let s = clean(cell).replace(/[$₹€£,\s]/g, '').replace(/%$/, '');
  let negative = false;
  if (/^\(.*\)$/.test(s)) { negative = true; s = s.slice(1, -1); }
  if (!/^-?\d+(\.\d+)?$/.test(s)) return null;
  const n = Number(s);
  return negative ? -n : n;
}

const ID_HEADER = /(^#$|\bid\b|pat ?num|patnum|phone|zip|postal|ssn|\bage\b)/i;
const TIME_HEADER = /(month|week|day|date|year|period|quarter|time)/i;
const MONTH = /^(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?(\s+\d{2,4})?$/i;
const CATEGORY_HEADER = /(provider|doctor|dentist|hygienist|category|status|type|carrier|insurance|procedure|source|stage|reason|clinic|operatory|method|code|description|service|plan|group|referr)/i;

function isTimeLabel(label: string) {
  return MONTH.test(label) || /^\d{4}(-\d{2}(-\d{2})?)?$/.test(label) || /^(q[1-4]\s*\d{4}|\d{4}\s*q[1-4])$/i.test(label)
    || /^week\b/i.test(label) || /^\d{1,2}\/\d{1,2}(\/\d{2,4})?$/.test(label);
}

/** "Jane Doe (#48)" → "Jane Doe". */
function labelOf(cell: string) {
  return clean(cell).replace(/\s*\(#\s?\d+\)\s*$/, '').trim();
}

export interface ChartPlan {
  kind: 'bar' | 'line';
  labelHeader: string;
  series: { key: string; header: string; color: string }[];
  data: Record<string, string | number>[];
  preferChart: boolean;
}

/** How (and whether) a table should be drawn as a chart. */
export function planChart(head: string[], body: string[][]): ChartPlan | null {
  if (head.length < 2 || body.length < 2 || body.length > 31) return null;
  const labels = body.map((r) => labelOf(r[0] ?? ''));
  const timeLike = TIME_HEADER.test(head[0]) || labels.filter(isTimeLabel).length >= Math.ceil(labels.length * 0.8);
  // The label column must be text (years and dates are fine), else this is a list of numbers, not groups.
  if (!timeLike && labels.filter((l) => toNumber(l) !== null).length > labels.length / 2) return null;

  const numeric = head.map((h, j) => j).filter((j) => j > 0 && !ID_HEADER.test(head[j]) && !(TIME_HEADER.test(head[j]) && /year/i.test(head[j]))
    && body.filter((r) => toNumber(r[j] ?? '') !== null).length >= Math.ceil(body.length * 0.8));
  if (!numeric.length) return null;

  // One axis only: further series must share the first one's scale (within 10×), never a second y-scale.
  const max = (j: number) => Math.max(...body.map((r) => Math.abs(toNumber(r[j] ?? '') ?? 0)));
  const first = max(numeric[0]);
  const chosen = [numeric[0], ...numeric.slice(1).filter((j) => {
    const m = max(j);
    return first > 0 && m > 0 && Math.max(m, first) / Math.min(m, first) <= 10;
  })].slice(0, MAX_SERIES);

  let data = body.map((r, i) => {
    const point: Record<string, string | number> = { label: labels[i] };
    chosen.forEach((j) => { point[`s${j}`] = toNumber(r[j] ?? '') ?? 0; });
    return point;
  });
  const kind: ChartPlan['kind'] = timeLike && body.length >= 3 ? 'line' : 'bar';
  if (kind === 'line') {
    const a = Date.parse(String(data[0].label));
    const b = Date.parse(String(data[data.length - 1].label));
    if (!Number.isNaN(a) && !Number.isNaN(b) && a > b) data = [...data].reverse();
  }
  return {
    kind,
    labelHeader: clean(head[0]),
    series: chosen.map((j, k) => ({ key: `s${j}`, header: clean(head[j]), color: SERIES_COLORS[k] })),
    data,
    preferChart: timeLike || CATEGORY_HEADER.test(head[0]),
  };
}

/** The patient a row is about: "Name (#48)" in any cell, a PatNum column, or a name the answer linked. */
export function rowPatient(head: string[], row: string[], known: AssistantPatient[]): AssistantPatient | null {
  for (const cell of row) {
    const m = clean(cell).match(/^(.*?)\s*\(#\s?(\d{1,9})\)\s*$/);
    if (m && /[a-z]/i.test(m[1])) return { patNum: Number(m[2]), name: m[1].trim() };
  }
  const idColumn = head.findIndex((h) => /^(pat ?num|patnum|patient ?#|patient id|#)$/i.test(clean(h)));
  if (idColumn >= 0) {
    const id = toNumber(row[idColumn] ?? '');
    if (id && Number.isInteger(id)) {
      const nameCell = row.find((c, j) => j !== idColumn && /[a-z]/i.test(c)) ?? '';
      return { patNum: id, name: labelOf(nameCell) || `Patient #${id}` };
    }
  }
  const first = labelOf(row[0] ?? '').toLowerCase();
  return known.find((p) => p.name.trim().toLowerCase() === first) ?? null;
}

/** CSV that opens cleanly in Excel: quoted where needed, and text that Excel would run as a formula made inert. */
export function toCsv(head: string[], body: string[][]): string {
  const cell = (value: string) => {
    let s = clean(value);
    if (/^[=+\-@\t\r]/.test(s) && toNumber(s) === null) s = `'${s}`;
    return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  return [head, ...body].map((r) => r.map(cell).join(',')).join('\r\n');
}

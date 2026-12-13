import { useMemo, useState, type ReactNode } from 'react';
import { BarChart3, ChevronRight, Download, Table2 } from 'lucide-react';
import {
  Bar, BarChart, CartesianGrid, LabelList, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from 'recharts';
import type { AssistantPatient } from './lib/backendAssistant';
import { clean, planChart, rowPatient, toCsv, toNumber, type ChartPlan } from './lib/answerTable';

/**
 * A table from an AI Assistant answer: rows that name a patient open them, the whole table
 * downloads as CSV, and numbers compared across months / providers / categories also show
 * as a chart (with the table one click away).
 */

function download(head: string[], body: string[][]) {
  const blob = new Blob([`﻿${toCsv(head, body)}`], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `smileos-assistant-${new Date().toISOString().slice(0, 10)}.csv`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

const compact = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 1 });
const full = new Intl.NumberFormat('en-US', { maximumFractionDigits: 2 });
const short = (label: string, max = 20) => (label.length > max ? `${label.slice(0, max - 1)}…` : label);
const axisTick = { fontSize: 9, fill: '#64748b' };

function ChartTooltip({ active, payload, label, plan }: { active?: boolean; payload?: { dataKey?: string | number; value?: number }[]; label?: string; plan: ChartPlan }) {
  if (!active || !payload?.length) return null;
  return (
    <div className="rounded-lg border border-slate-200 bg-white px-2.5 py-1.5 text-[10px] shadow-md">
      <p className="mb-0.5 font-bold text-slate-800">{label}</p>
      {payload.map((p) => {
        const s = plan.series.find((x) => x.key === p.dataKey);
        return (
          <p key={String(p.dataKey)} className="flex items-center gap-1.5 text-slate-600">
            <span className="h-2 w-2 rounded-sm" style={{ background: s?.color }} />
            {s?.header}: <b className="text-slate-900">{full.format(Number(p.value ?? 0))}</b>
          </p>
        );
      })}
    </div>
  );
}

function AnswerChart({ plan }: { plan: ChartPlan }) {
  const single = plan.series.length === 1;
  const title = single ? `${plan.series[0].header} by ${plan.labelHeader.toLowerCase()}` : `By ${plan.labelHeader.toLowerCase()}`;
  const legend = !single && (
    <div className="mb-1 flex flex-wrap gap-x-3 gap-y-1">
      {plan.series.map((s) => (
        <span key={s.key} className="flex items-center gap-1.5 text-[9.5px] font-semibold text-slate-600">
          <span className="h-2 w-2 rounded-sm" style={{ background: s.color }} />{s.header}
        </span>
      ))}
    </div>
  );

  if (plan.kind === 'line') {
    return (
      <figure className="px-2 pb-1 pt-2" aria-label={title}>
        <figcaption className="mb-1 px-1 text-[10px] font-bold text-slate-700">{title}</figcaption>
        <div className="px-1">{legend}</div>
        <ResponsiveContainer width="100%" height={190}>
          <LineChart data={plan.data} margin={{ top: 8, right: 12, bottom: 0, left: 0 }}>
            <CartesianGrid vertical={false} stroke="#eef2f7" />
            <XAxis dataKey="label" tick={axisTick} tickLine={false} axisLine={{ stroke: '#e2e8f0' }} tickFormatter={(v: string) => short(v, 10)} interval="preserveStartEnd" minTickGap={8} />
            <YAxis tick={axisTick} tickLine={false} axisLine={false} width={38} tickFormatter={(v: number) => compact.format(v)} />
            <Tooltip content={<ChartTooltip plan={plan} />} cursor={{ stroke: '#94a3b8', strokeDasharray: '3 3' }} />
            {plan.series.map((s) => (
              <Line key={s.key} type="monotone" dataKey={s.key} stroke={s.color} strokeWidth={2}
                dot={{ r: 4, strokeWidth: 2, stroke: '#ffffff', fill: s.color }} activeDot={{ r: 5, strokeWidth: 2, stroke: '#ffffff' }} isAnimationActive={false} />
            ))}
          </LineChart>
        </ResponsiveContainer>
      </figure>
    );
  }

  const longest = Math.max(...plan.data.map((d) => String(d.label).length));
  const labelWidth = Math.min(120, Math.max(48, Math.min(longest, 20) * 5.6));
  const rowHeight = single ? 24 : 16 + plan.series.length * 9;
  return (
    <figure className="px-2 pb-1 pt-2" aria-label={title}>
      <figcaption className="mb-1 px-1 text-[10px] font-bold text-slate-700">{title}</figcaption>
      <div className="px-1">{legend}</div>
      <ResponsiveContainer width="100%" height={Math.min(520, plan.data.length * rowHeight + 28)}>
        <BarChart data={plan.data} layout="vertical" margin={{ top: 4, right: single ? 44 : 12, bottom: 0, left: 0 }} barCategoryGap="22%" barGap={2}>
          <CartesianGrid horizontal={false} stroke="#eef2f7" />
          <XAxis type="number" tick={axisTick} tickLine={false} axisLine={false} tickFormatter={(v: number) => compact.format(v)} />
          <YAxis type="category" dataKey="label" tick={{ ...axisTick, fill: '#334155' }} tickLine={false} axisLine={{ stroke: '#e2e8f0' }} width={labelWidth} tickFormatter={(v: string) => short(v)} interval={0} />
          <Tooltip content={<ChartTooltip plan={plan} />} cursor={{ fill: '#f1f5f9' }} />
          {plan.series.map((s) => (
            <Bar key={s.key} dataKey={s.key} fill={s.color} radius={[0, 4, 4, 0]} maxBarSize={14} isAnimationActive={false}>
              {single && plan.data.length <= 12 && (
                <LabelList dataKey={s.key} position="right" formatter={(v: unknown) => compact.format(Number(v))} style={{ fontSize: 9, fill: '#475569', fontWeight: 600 }} />
              )}
            </Bar>
          ))}
        </BarChart>
      </ResponsiveContainer>
    </figure>
  );
}

export default function AssistantTable({ rows, patients, onOpenPatient, renderCell }: {
  rows: string[][];
  patients: AssistantPatient[];
  onOpenPatient: (patient: AssistantPatient) => void;
  renderCell: (text: string) => ReactNode;
}) {
  const [head, ...body] = rows;
  const plan = useMemo(() => (rows[0] ? planChart(rows[0], rows.slice(1)) : null), [rows]);
  const rowPatients = useMemo(() => (rows[0] ? rows.slice(1).map((r) => rowPatient(rows[0], r, patients)) : []), [rows, patients]);
  const [view, setView] = useState<'chart' | 'table' | null>(null);
  if (!head) return null;
  const shown = plan ? view ?? (plan.preferChart ? 'chart' : 'table') : 'table';
  const clickable = rowPatients.some(Boolean);
  const toggle = (value: 'chart' | 'table', icon: ReactNode, label: string) => (
    <button type="button" onClick={() => setView(value)} aria-pressed={shown === value}
      className={`flex items-center gap-1 rounded-md px-2 py-1 text-[9.5px] font-bold transition ${shown === value ? 'bg-white text-blue-700 shadow-sm' : 'text-slate-500 hover:text-slate-800'}`}>
      {icon}{label}
    </button>
  );

  return (
    <div className="my-2 overflow-hidden rounded-xl border border-slate-200 bg-white" data-testid="ai-answer-table">
      <div className="flex items-center gap-2 border-b border-slate-100 bg-slate-50/70 px-2 py-1.5">
        {plan && (
          <div className="flex rounded-lg bg-slate-100 p-0.5" role="group" aria-label="Show as">
            {toggle('chart', <BarChart3 size={11} />, 'Chart')}
            {toggle('table', <Table2 size={11} />, 'Table')}
          </div>
        )}
        <span className="text-[9.5px] text-slate-400">{body.length} {body.length === 1 ? 'row' : 'rows'}{clickable && shown === 'table' ? ' · click a patient to open' : ''}</span>
        <button type="button" onClick={() => download(head, body)} title="Download as CSV (opens in Excel)" data-testid="button-ai-table-csv"
          className="ml-auto flex items-center gap-1 rounded-md px-2 py-1 text-[9.5px] font-bold text-slate-500 hover:bg-white hover:text-blue-700">
          <Download size={11} />CSV
        </button>
      </div>
      {shown === 'chart' && plan ? <AnswerChart plan={plan} /> : (
        <div className="max-h-[360px] overflow-auto">
          <table className="w-full border-collapse text-left text-[10.5px]">
            <thead className="sticky top-0"><tr className="bg-slate-50">
              {head.map((c, j) => <th key={j} className="whitespace-nowrap px-2 py-1.5 font-bold text-slate-600">{renderCell(c)}</th>)}
              {clickable && <th className="w-4" aria-hidden />}
            </tr></thead>
            <tbody>{body.map((r, k) => {
              const patient = rowPatients[k];
              const open = patient ? () => onOpenPatient(patient) : undefined;
              return (
                <tr key={k} onClick={open} tabIndex={patient ? 0 : undefined} title={patient ? `Open ${patient.name}` : undefined}
                  onKeyDown={patient ? (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open?.(); } } : undefined}
                  className={`border-t border-slate-100 ${patient ? 'cursor-pointer hover:bg-blue-50/70 focus:bg-blue-50 focus:outline-none' : ''}`}>
                  {r.map((c, j) => <td key={j} className={`px-2 py-1.5 text-slate-700 ${toNumber(c) !== null ? 'text-right tabular-nums' : ''}`}>{renderCell(c)}</td>)}
                  {clickable && <td className="pr-1.5 text-slate-300">{patient && <ChevronRight size={12} />}</td>}
                </tr>
              );
            })}</tbody>
          </table>
        </div>
      )}
    </div>
  );
}

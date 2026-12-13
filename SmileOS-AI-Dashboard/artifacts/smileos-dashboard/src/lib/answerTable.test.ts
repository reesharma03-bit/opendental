import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { planChart, rowPatient, toCsv, toNumber } from './answerTable';

test('reads amounts the way the assistant writes them', () => {
  assert.equal(toNumber('$1,234.50'), 1234.5);
  assert.equal(toNumber('**12%**'), 12);
  assert.equal(toNumber('(40.00)'), -40);
  assert.equal(toNumber('D1110'), null);
  assert.equal(toNumber(''), null);
});

test('months become a line chart in time order', () => {
  const plan = planChart(['Month', 'Collections'], [['2026-11', '9,800.00'], ['2026-10', '12,450.00'], ['2026-09', '8,000']]);
  assert.ok(plan);
  assert.equal(plan.kind, 'line');
  assert.equal(plan.preferChart, true);
  assert.deepEqual(plan.data.map((d) => d.label), ['2026-09', '2026-10', '2026-11']);
  assert.deepEqual(plan.data.map((d) => d.s1), [8000, 12450, 9800]);
});

test('providers become bars; a second measure on another scale is left out (one axis only)', () => {
  const plan = planChart(['Provider', 'Production', 'Visits'],
    [['Dr Smith', '42,000'], ['Dr Lee', '35,500'], ['Hyg Ann', '12,100']].map((r, i) => [...r, String(10 + i)]));
  assert.ok(plan);
  assert.equal(plan.kind, 'bar');
  assert.deepEqual(plan.series.map((s) => s.header), ['Production']);
});

test('measures on the same scale are charted together', () => {
  const plan = planChart(['Month', 'Production', 'Collections'], [['Sep', '100', '90'], ['Oct', '120', '80'], ['Nov', '110', '130']]);
  assert.deepEqual(plan?.series.map((s) => s.header), ['Production', 'Collections']);
});

test('a patient list is offered as a chart but shown as a table; IDs, ages and phones are never charted', () => {
  const plan = planChart(['Patient', 'PatNum', 'Age', 'Balance'], [['Jane Doe', '48', '40', '320.00'], ['Sam Roe', '51', '33', '120.00']]);
  assert.ok(plan);
  assert.equal(plan.preferChart, false);
  assert.deepEqual(plan.series.map((s) => s.header), ['Balance']);
  assert.equal(planChart(['Patient', 'Phone'], [['Jane', '5551234'], ['Sam', '5559876']]), null);
  assert.equal(planChart(['Name', 'Allergy'], [['Jane', 'Penicillin'], ['Sam', 'Latex']]), null);
  assert.equal(planChart(['Total'], [['5']]), null);
});

test('rows that name a patient open that patient, other "#" numbers do not', () => {
  assert.deepEqual(rowPatient(['Patient', 'Balance'], ['**Jane Doe (#48)**', '320'], []), { patNum: 48, name: 'Jane Doe' });
  assert.deepEqual(rowPatient(['Name', 'PatNum'], ['Sam Roe', '51'], []), { patNum: 51, name: 'Sam Roe' });
  assert.deepEqual(rowPatient(['Name', 'Due'], ['Ann Poe', '2026-12-01'], [{ patNum: 7, name: 'Ann Poe' }]), { patNum: 7, name: 'Ann Poe' });
  assert.equal(rowPatient(['Claim', 'Amount'], ['Claim #5521', '90'], []), null);
});

test('CSV quotes what needs quoting and keeps Excel from running formulas', () => {
  const csv = toCsv(['Name', 'Note', 'Amount'], [['Doe, Jane', '=HYPERLINK("x")', '-12.50'], ['**Sam**', 'said "hi"', '5']]);
  assert.equal(csv, 'Name,Note,Amount\r\n"Doe, Jane","\'=HYPERLINK(""x"")",-12.50\r\nSam,"said ""hi""",5');
});

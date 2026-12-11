// Patient endpoints: GET /api/patients (+?LName=&FName= search), POST /api/patients.
import { pick, pickNum, request, type Raw } from './backend';

export interface BackendPatient {
  recordKey: string;
  patNum: number;
  procedure: string;
  firstName: string;
  lastName: string;
  middleInitial: string;
  preferred: string;
  birthdate: string;
  gender: string;
  position: string;
  email: string;
  phone: string;
  homePhone: string;
  workPhone: string;
  textMessagePermission: string;
  address: string;
  address2: string;
  city: string;
  state: string;
  clinicAbbr: string;
  zip: string;
  status: string;
  chartNumber: string;
  preferContactMethod: string;
  medUrgNote: string;
  apptModNote: string;
  dateFirstVisit: string;
  language: string;
  medicaidId: string;
}

export function mapBackendPatient(raw: Raw): BackendPatient {
  const patNum = pickNum(raw, 'pat_num', 'patNum', 'PatNum') ?? 0;
  return {
    recordKey: pick(raw, 'record_key', 'recordKey') || `P-${patNum}`,
    patNum,
    procedure: pick(raw, 'procedure', 'Procedure') || '',
    firstName: pick(raw, 'f_name', 'fname', 'fName', 'FName'),
    lastName: pick(raw, 'l_name', 'lname', 'lName', 'LName'),
    middleInitial: pick(raw, 'middle_i', 'middleI', 'middlei', 'MiddleI'),
    preferred: pick(raw, 'preferred', 'Preferred'),
    birthdate: pick(raw, 'birthdate', 'Birthdate'),
    gender: pick(raw, 'gender', 'Gender'),
    position: pick(raw, 'position', 'Position'),
    email: pick(raw, 'email', 'Email'),
    phone: pick(raw, 'wireless_phone', 'wirelessphone', 'WirelessPhone'),
    homePhone: pick(raw, 'hm_phone', 'hmPhone', 'HmPhone'),
    workPhone: pick(raw, 'wk_phone', 'wkPhone', 'WkPhone'),
    textMessagePermission: pick(raw, 'txt_msg_ok', 'txtMsgOk', 'TxtMsgOk'),
    address: pick(raw, 'address', 'Address'),
    address2: pick(raw, 'address2', 'Address2'),
    city: pick(raw, 'city', 'City'),
    state: pick(raw, 'state', 'State'),
    clinicAbbr: pick(raw, 'clinic_abbr', 'clinicAbbr'),
    zip: pick(raw, 'zip', 'Zip'),
    status: pick(raw, 'pat_status', 'patstatus', 'PatStatus'),
    chartNumber: pick(raw, 'chart_number', 'chartNumber', 'ChartNumber'),
    preferContactMethod: pick(raw, 'prefer_contact_method', 'preferContactMethod', 'PreferContactMethod'),
    medUrgNote: pick(raw, 'med_urg_note', 'medUrgNote', 'MedUrgNote'),
    apptModNote: pick(raw, 'appt_mod_note', 'apptModNote', 'ApptModNote'),
    dateFirstVisit: pick(raw, 'date_first_visit', 'dateFirstVisit', 'DateFirstVisit'),
    language: pick(raw, 'language', 'Language'),
    medicaidId: pick(raw, 'medicaid_id', 'medicaidId', 'MedicaidID', 'MedicaidId'),
  };
}

export async function listSupabasePatients(search: string): Promise<BackendPatient[]> {
  const term = search.trim();
  const path = '/api/patients/database';
  const query = term ? `?${new URLSearchParams({ Search: term })}` : '';
  return (await request<Raw[]>(`${path}${query}`)).map(mapBackendPatient);
}

export async function listBackendPatients(search: string): Promise<BackendPatient[]> {
  const term = search.trim();
  if (!term) return (await request<Raw[]>('/api/patients')).map(mapBackendPatient);
  const [byLast, byFirst] = await Promise.all([
    request<Raw[]>(`/api/patients?${new URLSearchParams({ LName: term })}`),
    request<Raw[]>(`/api/patients?${new URLSearchParams({ FName: term })}`),
  ]);
  const seen = new Map<number, BackendPatient>();
  [...byLast, ...byFirst].map(mapBackendPatient).forEach((p) => seen.set(p.patNum, p));
  return [...seen.values()];
}

export async function listProcedureCodes(): Promise<string[]> {
  return (await request<string[]>('/api/procedure-codes')) ?? [];
}

export async function listPatientsByProcedure(procCode: string | null): Promise<BackendPatient[]> {
  const query = procCode ? `?${new URLSearchParams({ procCode })}` : '';
  return (await request<Raw[]>(`/api/patients/by-procedure${query}`)).map(mapBackendPatient);
}

/** Where a patient stands, worked out by the backend from their Open Dental data. */
export interface PatientPipeline {
  source: string;
  stage: string;
  caseValue: number;
  nextStep: string;
}

/** Every patient's source, stage, case value and next step, by PatNum. */
export async function listPatientPipeline(): Promise<Map<number, PatientPipeline>> {
  const rows = (await request<Raw[]>('/api/patients/pipeline')) ?? [];
  const byPatNum = new Map<number, PatientPipeline>();
  for (const raw of rows) {
    const patNum = pickNum(raw, 'pat_num', 'patNum') ?? 0;
    if (!patNum) continue;
    byPatNum.set(patNum, {
      source: pick(raw, 'source') || 'Not recorded',
      stage: pick(raw, 'stage') || 'Lead',
      caseValue: pickNum(raw, 'case_value', 'caseValue') ?? 0,
      nextStep: pick(raw, 'next_step', 'nextStep') || '',
    });
  }
  return byPatNum;
}

export async function createBackendPatient(input: Record<string, string>): Promise<void> {
  const src: Record<string, string> = {};
  for (const [k, v] of Object.entries(input)) {
    if (v !== undefined && v !== null && String(v).trim() !== '') src[k] = String(v);
  }
  // The REST API binds snake_case (global SNAKE_CASE strategy), but we also send
  // camel/Pascal variants per field so the body still binds if naming changes;
  // Spring ignores unknown keys.
  const body: Record<string, string> = {};
  const set = (value: string | undefined, ...keys: string[]) => {
    if (!value) return;
    keys.forEach((k) => (body[k] = value));
  };
  set(src.firstName, 'fname', 'f_name', 'FName');
  set(src.lastName, 'lname', 'l_name', 'LName');
  set(src.middleName, 'middle_i', 'middleI', 'MiddleI');
  set(src.preferredName, 'preferred', 'Preferred');
  set(src.position, 'position', 'Position');
  set(src.birthdate, 'birthdate', 'Birthdate');
  set(src.gender, 'gender', 'Gender');
  set(src.status, 'pat_status', 'patStatus', 'PatStatus');
  set(src.phone, 'wireless_phone', 'wirelessPhone', 'WirelessPhone');
  set(src.homePhone, 'hm_phone', 'hmPhone', 'HmPhone');
  set(src.workPhone, 'wk_phone', 'wkPhone', 'WkPhone');
  set(src.email, 'email', 'Email');
  set(src.address, 'address', 'Address');
  set(src.address2, 'address2', 'Address2');
  set(src.city, 'city', 'City');
  set(src.state, 'state', 'State');
  set(src.zip, 'zip', 'Zip');
  set(src.preferContactMethod, 'prefer_contact_method', 'preferContactMethod', 'PreferContactMethod');
  set(src.txtMsgOk, 'txt_msg_ok', 'txtMsgOk', 'TxtMsgOk');
  await request<{ status: string }>('/api/patients/database', { method: 'POST', body: JSON.stringify(body) });
}

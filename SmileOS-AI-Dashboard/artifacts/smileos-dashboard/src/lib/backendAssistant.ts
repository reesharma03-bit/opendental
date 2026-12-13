// AI Assistant: POST /api/assistant answers questions from our database (read-only tools).
// POST /api/assistant/stream gives the same answer, preceded by what it is doing as it works.
// The conversation is kept in this browser tab only (sessionStorage, gone when the tab closes), for
// the signed-in user and clinic it belongs to, and forgotten on sign-in and sign-out.
import { BACKEND_URL, chosenClinic, failure, pick, pickNum, request, type Raw } from './backend';

export interface AssistantTurn { role: 'user' | 'assistant'; text: string }
export interface AssistantPatient { patNum: number; name: string }
export interface AssistantAnswer { answer: string; toolsUsed: string[]; patients: AssistantPatient[] }

const CONVERSATION_KEY = 'smileos:assistant-conversation';
const MAX_SAVED_TURNS = 30;

/** The saved conversation, if it belongs to {@code owner} (user + clinic); otherwise none. */
export function loadConversation<T>(owner: string): T[] {
  try {
    const saved = JSON.parse(sessionStorage.getItem(CONVERSATION_KEY) ?? 'null') as { owner?: string; turns?: T[] } | null;
    return saved?.owner === owner && Array.isArray(saved.turns) ? saved.turns : [];
  } catch {
    return [];
  }
}

export function saveConversation<T>(owner: string, turns: T[]) {
  try {
    if (!turns.length) sessionStorage.removeItem(CONVERSATION_KEY);
    else sessionStorage.setItem(CONVERSATION_KEY, JSON.stringify({ owner, turns: turns.slice(-MAX_SAVED_TURNS) }));
  } catch {
    // storage full or unavailable: the conversation just isn't kept
  }
}

/** On sign-in and sign-out: no one sees an earlier user's conversation. */
export function forgetConversation() {
  try {
    sessionStorage.removeItem(CONVERSATION_KEY);
  } catch {
    // nothing stored
  }
}

export async function getAssistantStatus(): Promise<{ configured: boolean }> {
  const raw = await request<Raw>('/api/assistant/status');
  return { configured: raw.configured === true };
}

/** The backend serialises with snake_case; accept either spelling. */
function toAnswer(raw: Raw): AssistantAnswer {
  const tools = (raw.tools_used ?? raw.toolsUsed ?? []) as string[];
  const patients = ((raw.patients ?? []) as Raw[]).map((p) => ({
    patNum: pickNum(p, 'pat_num', 'patNum') ?? 0,
    name: pick(p, 'name'),
  })).filter((p) => p.patNum !== 0);
  return { answer: pick(raw, 'answer'), toolsUsed: tools, patients };
}

export async function askAssistant(messages: AssistantTurn[]): Promise<AssistantAnswer> {
  return toAnswer(await request<Raw>('/api/assistant', { method: 'POST', body: JSON.stringify({ messages }) }));
}

/**
 * Asks, calling {@code onStep} with each step the assistant reports ("Searching the practice
 * database") until the answer arrives. The reply is one JSON event per line.
 */
export async function askAssistantStream(messages: AssistantTurn[], onStep: (step: string) => void,
                                         signal?: AbortSignal): Promise<AssistantAnswer> {
  const path = '/api/assistant/stream';
  const res = await fetch(`${BACKEND_URL}${path}`, {
    method: 'POST',
    credentials: 'include',
    signal,
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/x-ndjson',
      ...(chosenClinic() ? { 'X-SmileOS-Clinic': chosenClinic() } : {}),
    },
    body: JSON.stringify({ messages }),
  });
  if (!res.ok) await failure(res, path);

  let answer: AssistantAnswer | null = null;
  const handle = (line: string) => {
    if (!line.trim()) return;
    const event = JSON.parse(line) as Raw;
    if (event.type === 'step') onStep(pick(event, 'text'));
    else if (event.type === 'answer') answer = toAnswer(event);
    else if (event.type === 'error') throw new Error(pick(event, 'message') || 'The AI Assistant could not answer that.');
  };

  if (!res.body) {
    (await res.text()).split('\n').forEach(handle);
  } else {
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffered = '';
    for (;;) {
      const { done, value } = await reader.read();
      buffered += decoder.decode(value, { stream: !done });
      const lines = buffered.split('\n');
      buffered = lines.pop() ?? '';
      lines.forEach(handle);
      if (done) break;
    }
    handle(buffered);
  }
  if (!answer) throw new Error('The answer was cut off. Please try again.');
  return answer;
}

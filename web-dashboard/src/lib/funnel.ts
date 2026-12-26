import { sendFunnelEvent } from "@/lib/api";
import type { FunnelStage } from "@/types/workflow";

const SESSION_KEY = "ru_beacon_funnel_sid";
const SENT_PREFIX = "ru_beacon_funnel_sent:";
const MAX_METADATA_BYTES = 2048;

function getAnonymousSessionId(): string | null {
  if (typeof window === "undefined") return null;
  try {
    let sid = window.sessionStorage.getItem(SESSION_KEY);
    if (!sid) {
      const rand =
        typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
          ? crypto.randomUUID()
          : `${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 12)}`;
      sid = `fs_${rand}`.slice(0, 64);
      window.sessionStorage.setItem(SESSION_KEY, sid);
    }
    return sid.slice(0, 64);
  } catch {
    return null;
  }
}

/**
 * 비식별 6단계 퍼널 이벤트 전송기.
 * 동일 세션 내 중복 단계 전송을 억제하고 오류를 외부로 전파하지 않음.
 */
export async function trackFunnelStage(
  stage: FunnelStage,
  opts: { tenantId?: string | null; metadata?: Record<string, string | number | boolean> } = {}
): Promise<boolean> {
  const sessionId = getAnonymousSessionId();
  if (!sessionId) return false;

  try {
    const sentKey = `${SENT_PREFIX}${stage}`;
    if (window.sessionStorage.getItem(sentKey) === "1") {
      return false;
    }
    const rawMeta = JSON.stringify(opts.metadata ?? {});
    const metaBytes = new TextEncoder().encode(rawMeta).length;
    const safeMeta = metaBytes <= MAX_METADATA_BYTES ? rawMeta : "{}";

    const ok = await sendFunnelEvent({
      sessionId,
      stage,
      tenantId: opts.tenantId ?? null,
      metadata: safeMeta,
    });
    if (ok) {
      window.sessionStorage.setItem(sentKey, "1");
    }
    return ok;
  } catch {
    return false;
  }
}

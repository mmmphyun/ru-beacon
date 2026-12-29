"use client";

import React, { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import type { FeedbackCategory } from "@/types/workflow";
import { ApiError, submitFeedback } from "@/lib/api";
import { Button } from "@/components/ui/button";
import { AlertTriangle, Check, MessageSquarePlus, X } from "lucide-react";

const CATEGORY_OPTIONS: Array<{ value: FeedbackCategory; label: string }> = [
  { value: "BUG", label: "버그 제보" },
  { value: "FEATURE", label: "기능 제안" },
  { value: "UX", label: "연동 도움 요청" },
  { value: "GENERAL", label: "일반 의견" },
];

const MIN_LEN = 5;
const MAX_LEN = 2000;

interface FeedbackModalProps {
  tenantId?: string | null;
  variant?: "floating" | "header";
}

export function FeedbackModal({ tenantId, variant = "floating" }: FeedbackModalProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);
  const pressedOutsideRef = useRef(false);
  const toastTimerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (toastTimerRef.current !== null) clearTimeout(toastTimerRef.current);
    };
  }, []);

  const [category, setCategory] = useState<FeedbackCategory>("BUG");
  const [message, setMessage] = useState("");
  const [touched, setTouched] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [toast, setToast] = useState<string | null>(null);

  const trimmedLen = message.trim().length;
  const validationError =
    touched && (trimmedLen < MIN_LEN || trimmedLen > MAX_LEN)
      ? `피드백은 ${MIN_LEN}자 이상 ${MAX_LEN}자 이하로 입력해 주세요.`
      : null;

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;

    const handleClose = () => {
      dialog.returnValue = "";
    };

    const isOutside = (e: PointerEvent) => {
      const r = dialog.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };

    const handlePointerDown = (e: PointerEvent) => {
      if ("closedBy" in HTMLDialogElement.prototype) return;
      pressedOutsideRef.current = isOutside(e);
    };

    const handlePointerUp = (e: PointerEvent) => {
      if ("closedBy" in HTMLDialogElement.prototype) return;
      if (pressedOutsideRef.current && isOutside(e)) {
        dialog.close();
      }
      pressedOutsideRef.current = false;
    };

    dialog.addEventListener("close", handleClose);
    dialog.addEventListener("pointerdown", handlePointerDown);
    dialog.addEventListener("pointerup", handlePointerUp);
    return () => {
      dialog.removeEventListener("close", handleClose);
      dialog.removeEventListener("pointerdown", handlePointerDown);
      dialog.removeEventListener("pointerup", handlePointerUp);
    };
  }, []);

  const openModal = () => {
    setErrorMsg(null);
    dialogRef.current?.showModal();
  };

  const closeModal = () => {
    dialogRef.current?.close();
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setTouched(true);
    setErrorMsg(null);
    const trimmed = message.trim();
    if (trimmed.length < MIN_LEN || trimmed.length > MAX_LEN) {
      textareaRef.current?.focus();
      return;
    }

    setSubmitting(true);
    try {
      const res = await submitFeedback({
        category,
        message: trimmed,
        tenantId: tenantId ?? null,
        pageUrl: typeof window !== "undefined" ? window.location.pathname : null,
      });
      setMessage("");
      setTouched(false);
      setCategory("BUG");
      closeModal();
      setToast(
        res?.status === "LOGGED_ONLY"
          ? "의견을 서버에 기록했습니다. (디스코드 채널 미연동)"
          : "의견이 #베타-피드백 채널로 전달되었습니다."
      );
      if (toastTimerRef.current !== null) clearTimeout(toastTimerRef.current);
      toastTimerRef.current = window.setTimeout(() => setToast(null), 4000);
    } catch (err) {
      // 429/502 등 실패 시 작성 중인 내용을 보존함
      setErrorMsg(
        err instanceof ApiError
          ? err.message
          : "피드백 전송에 실패했습니다. 잠시 후 다시 시도해 주세요."
      );
    } finally {
      setSubmitting(false);
    }
  };

  const toastNode = toast ? (
    <div
      role="status"
      className="fixed bottom-5 right-5 z-[70] flex items-center gap-2 rounded border border-success/40 bg-card px-3.5 py-2.5 text-xs text-success shadow-elevation-3"
    >
      <Check className="w-4 h-4 shrink-0" />
      <span>{toast}</span>
    </div>
  ) : null;

  return (
    <>
      {variant === "header" ? (
        <Button
          type="button"
          variant="outline"
          size="sm"
          data-tour="feedback-trigger"
          onClick={openModal}
          className="h-7 px-2 text-[11px] gap-1 shrink-0"
        >
          <MessageSquarePlus className="w-3.5 h-3.5" />
          <span className="hidden sm:inline">의견 보내기</span>
        </Button>
      ) : (
        <Button
          type="button"
          size="sm"
          onClick={openModal}
          className="fixed bottom-5 right-5 z-40 h-9 px-3.5 rounded shadow-elevation-3 gap-1.5"
        >
          <MessageSquarePlus className="w-4 h-4" />
          의견 보내기
        </Button>
      )}

      {toastNode && (typeof document !== "undefined" ? createPortal(toastNode, document.body) : toastNode)}

      <dialog
        ref={dialogRef}
        aria-labelledby="feedback-modal-title"
        {...({ closedby: "any" } as Record<string, string>)}
        className="w-full max-w-md rounded border border-border bg-card p-0 text-foreground shadow-xl"
      >
        <form onSubmit={handleSubmit} className="p-5 space-y-4">
          <div className="flex items-start justify-between gap-3">
            <div className="space-y-1">
              <h2 id="feedback-modal-title" className="text-base font-bold text-foreground">
                의견 보내기
              </h2>
              <p className="text-xs text-muted-foreground">
                불편했던 점이나 원하던 기능을 짧게 적어 주세요. 디스코드 #베타-피드백 채널로 바로 전달됩니다.
              </p>
            </div>
            <button
              type="button"
              onClick={closeModal}
              aria-label="피드백 창 닫기"
              className="p-1 rounded text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            >
              <X className="w-4 h-4" />
            </button>
          </div>

          <fieldset className="space-y-2">
            <legend className="text-xs font-semibold text-foreground">유형 선택</legend>
            <div className="grid grid-cols-2 gap-2">
              {CATEGORY_OPTIONS.map((opt) => (
                <label
                  key={opt.value}
                  className={`flex items-center gap-2 rounded border px-3 py-2 text-xs cursor-pointer transition-colors ${
                    category === opt.value
                      ? "border-primary bg-primary/10 text-foreground font-medium"
                      : "border-border bg-surface text-muted-foreground hover:text-foreground"
                  }`}
                >
                  <input
                    type="radio"
                    name="feedback-category"
                    value={opt.value}
                    checked={category === opt.value}
                    onChange={() => setCategory(opt.value)}
                    className="accent-primary"
                  />
                  <span>{opt.label}</span>
                </label>
              ))}
            </div>
          </fieldset>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <label htmlFor="feedback-message" className="text-xs font-semibold text-foreground">
                내용
              </label>
              <span className="score text-[10px] text-muted-foreground">
                {trimmedLen} / {MAX_LEN}
              </span>
            </div>
            <textarea
              ref={textareaRef}
              id="feedback-message"
              name="message"
              rows={4}
              maxLength={MAX_LEN}
              required
              value={message}
              aria-invalid={Boolean(validationError)}
              aria-describedby={validationError ? "feedback-message-error" : undefined}
              onBlur={() => setTouched(true)}
              onChange={(e) => {
                setMessage(e.target.value);
                if (errorMsg) setErrorMsg(null);
              }}
              onKeyDown={(e) => {
                if (e.key === "Enter" && e.nativeEvent.isComposing) {
                  e.stopPropagation();
                }
              }}
              placeholder="발생한 상황이나 개선 아이디어를 입력해 주세요."
              className="w-full rounded border border-input bg-background px-3 py-2 text-xs text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary"
            />
            {validationError && (
              <p id="feedback-message-error" role="alert" className="text-[11px] text-destructive">
                {validationError}
              </p>
            )}
          </div>

          {errorMsg && (
            <div
              role="alert"
              className="flex items-center gap-2 rounded border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive"
            >
              <AlertTriangle className="w-3.5 h-3.5 shrink-0" />
              <span>{errorMsg}</span>
            </div>
          )}

          <div className="flex items-center justify-end gap-2 pt-1">
            <Button type="button" variant="outline" size="sm" onClick={closeModal} className="h-8 text-xs">
              취소
            </Button>
            <Button type="submit" size="sm" disabled={submitting} className="h-8 text-xs">
              {submitting ? "전송 중..." : "피드백 전송"}
            </Button>
          </div>
        </form>
      </dialog>
    </>
  );
}

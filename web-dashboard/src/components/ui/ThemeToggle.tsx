"use client";

import React, { useEffect, useState } from "react";
import { Button } from "@/components/ui/button";
import { Sun, Moon } from "lucide-react";

export function ThemeToggle() {
  const [isDark, setIsDark] = useState(true);
  const [mounted, setMounted] = useState(false);

  useEffect(() => {
    setMounted(true);
    let saved: string | null = null;
    try {
      saved = localStorage.getItem("theme");
    } catch {
      // 스토리지 접근이 차단된 iframe·프라이빗 환경에서는 기본 다크 모드를 유지함
    }
    const useDark = saved !== "light";
    document.documentElement.classList.toggle("dark", useDark);
    setIsDark(useDark);
  }, []);

  const toggleTheme = () => {
    const nextDark = !isDark;
    document.documentElement.classList.toggle("dark", nextDark);
    try {
      localStorage.setItem("theme", nextDark ? "dark" : "light");
    } catch {
      // 스토리지 쓰기 실패 시 메모리 상태와 DOM 클래스만 전환함
    }
    setIsDark(nextDark);
  };

  if (!mounted) {
    return (
      <Button
        type="button"
        variant="outline"
        size="icon"
        aria-label="테마 전환"
        className="border-border text-muted-foreground"
      >
        <span className="sr-only">테마 전환</span>
      </Button>
    );
  }

  return (
    <Button
      type="button"
      variant="outline"
      size="icon"
      onClick={toggleTheme}
      aria-pressed={isDark}
      aria-label="다크 모드"
      className="border-border text-foreground hover:bg-muted/60 transition-colors"
      title={isDark ? "라이트 모드로 전환" : "다크 모드로 전환"}
    >
      {isDark ? <Sun className="w-4 h-4 text-warning" aria-hidden="true" /> : <Moon className="w-4 h-4 text-foreground" aria-hidden="true" />}
    </Button>
  );
}

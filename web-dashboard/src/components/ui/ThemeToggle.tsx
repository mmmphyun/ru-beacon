"use client";

import React, { useEffect, useState } from "react";
import { Button } from "@/components/ui/button";
import { Sun, Moon } from "lucide-react";

export function ThemeToggle() {
  const [isDark, setIsDark] = useState(true);
  const [mounted, setMounted] = useState(false);

  useEffect(() => {
    setMounted(true);
    const saved = localStorage.getItem("theme");
    // 기본 테마는 다크 모드로 고정하고, 명시적으로 light를 저장한 경우에만 라이트 모드를 적용함
    const useDark = saved !== "light";
    document.documentElement.classList.toggle("dark", useDark);
    setIsDark(useDark);
  }, []);

  const toggleTheme = () => {
    if (isDark) {
      document.documentElement.classList.remove("dark");
      localStorage.setItem("theme", "light");
      setIsDark(false);
    } else {
      document.documentElement.classList.add("dark");
      localStorage.setItem("theme", "dark");
      setIsDark(true);
    }
  };

  if (!mounted) {
    return (
      <Button
        type="button"
        variant="outline"
        size="sm"
        aria-label="테마 전환"
        className="w-8 h-8 p-0 border-border text-muted-foreground"
      >
        <span className="sr-only">테마 전환</span>
      </Button>
    );
  }

  return (
    <Button
      type="button"
      variant="outline"
      size="sm"
      onClick={toggleTheme}
      aria-pressed={isDark}
      aria-label={isDark ? "라이트 모드로 전환" : "다크 모드로 전환"}
      className="w-8 h-8 p-0 border-border text-muted-foreground hover:text-foreground transition-colors"
      title={isDark ? "라이트 모드로 전환" : "다크 모드로 전환"}
    >
      {isDark ? <Sun className="w-3.5 h-3.5 text-warning" aria-hidden="true" /> : <Moon className="w-3.5 h-3.5 text-foreground" aria-hidden="true" />}
    </Button>
  );
}

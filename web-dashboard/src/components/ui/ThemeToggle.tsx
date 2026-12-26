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
    const mql = window.matchMedia("(prefers-color-scheme: dark)");

    const applyTheme = (dark: boolean) => {
      document.documentElement.classList.toggle("dark", dark);
      setIsDark(dark);
    };

    if (saved === "dark") {
      applyTheme(true);
    } else if (saved === "light") {
      applyTheme(false);
    } else {
      applyTheme(mql.matches);
    }

    // 사용자가 수동 테마를 저장하지 않은 경우 OS 테마 변경을 즉시 반영함
    const handleSystemChange = (event: MediaQueryListEvent) => {
      if (!localStorage.getItem("theme")) {
        applyTheme(event.matches);
      }
    };
    mql.addEventListener?.("change", handleSystemChange);
    return () => {
      mql.removeEventListener?.("change", handleSystemChange);
    };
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
      {isDark ? <Sun className="w-3.5 h-3.5 text-warning" /> : <Moon className="w-3.5 h-3.5 text-foreground" />}
      <span className="sr-only">테마 전환</span>
    </Button>
  );
}

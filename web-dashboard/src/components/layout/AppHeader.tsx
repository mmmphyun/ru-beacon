"use client";

import React from "react";
import Link from "next/link";
import { RuBeaconLogo } from "@/components/brand/RuBeaconLogo";
import { ThemeToggle } from "@/components/ui/ThemeToggle";

const MAX_WIDTH_CLASS = {
  "5xl": "max-w-5xl",
  "6xl": "max-w-6xl",
  "7xl": "max-w-7xl",
  full: "w-full",
} as const;

interface AppHeaderProps {
  maxWidth?: "5xl" | "6xl" | "7xl" | "full";
  brandLabel?: string;
  context?: React.ReactNode;
  nav?: React.ReactNode;
  actions?: React.ReactNode;
  showThemeToggle?: boolean;
}

export function AppHeader({
  maxWidth = "7xl",
  brandLabel = "Ru-Beacon",
  context,
  nav,
  actions,
  showThemeToggle = true,
}: AppHeaderProps) {
  return (
    <header className="sticky top-0 z-50 border-b border-border bg-background/90 backdrop-blur">
      <div className={`${MAX_WIDTH_CLASS[maxWidth]} mx-auto px-4 sm:px-6 h-14 flex items-center justify-between gap-3`}>
        <div className="flex items-center gap-2.5 min-w-0">
          <Link
            href="/"
            className="flex items-center gap-2 shrink-0 rounded focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring hover:opacity-85 transition-opacity"
          >
            <RuBeaconLogo size={22} decorative />
            <span className="headline font-bold text-sm tracking-tight text-foreground whitespace-nowrap">
              {brandLabel}
            </span>
          </Link>

          {context && (
            <>
              <span aria-hidden="true" className="text-border shrink-0">
                /
              </span>
              <div className="flex items-center gap-2 min-w-0">{context}</div>
            </>
          )}
        </div>

        {nav && <div className="hidden md:flex items-center gap-6">{nav}</div>}

        <div className="flex items-center gap-2 shrink-0">
          {actions}
          {showThemeToggle && <ThemeToggle />}
        </div>
      </div>
    </header>
  );
}

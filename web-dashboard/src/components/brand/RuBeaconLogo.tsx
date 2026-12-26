import React from "react";

interface RuBeaconLogoProps {
  size?: number;
  className?: string;
  decorative?: boolean;
}

export function RuBeaconLogo({ size = 24, className = "", decorative = false }: RuBeaconLogoProps) {
  const a11yProps = decorative
    ? { "aria-hidden": true as const }
    : { role: "img" as const, "aria-label": "Ru-Beacon 로고" };

  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 32 32"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      className={`shrink-0 ${className}`}
      {...a11yProps}
    >
      {/* 외곽 육각 셸 (Ruby 구조 프레임) */}
      <polygon
        points="16,3 27,9.5 27,22.5 16,29 5,22.5 5,9.5"
        stroke="hsl(var(--primary))"
        strokeWidth="2"
        fill="hsl(var(--primary))"
        fillOpacity="0.1"
      />

      {/* 외곽 단면 음영 */}
      <path d="M16 3L27 9.5L20 14L16 11.5L12 14L5 9.5L16 3Z" fill="hsl(var(--sand))" fillOpacity="0.28" />
      <path d="M5 9.5L12 14V21L16 23.5V29L5 22.5V9.5Z" fill="hsl(var(--primary))" fillOpacity="0.25" />
      <path d="M27 9.5L20 14V21L16 23.5V29L27 22.5V9.5Z" fill="hsl(var(--primary))" fillOpacity="0.45" />

      {/* 내부 부유 비콘 큐브 */}
      <path d="M16 11.5L20 14L16 16.5L12 14L16 11.5Z" fill="hsl(var(--sand))" />
      <path d="M12 14L16 16.5V21.5L12 19V14Z" fill="hsl(var(--primary))" />
      <path d="M16 16.5L20 14V19L16 21.5V16.5Z" fill="hsl(var(--sand-strong))" />

      {/* 중앙 키스톤 빔 */}
      <polygon points="16,3 17.5,3.9 17.5,12.4 16,11.5 14.5,12.4 14.5,3.9" fill="hsl(var(--sand))" />
    </svg>
  );
}

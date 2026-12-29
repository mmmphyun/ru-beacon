import React from "react";
import { notFound } from "next/navigation";
import { cookies } from "next/headers";
import { AdminConsoleClient } from "./AdminConsoleClient";

interface UserProfileResponse {
  discordUserId: string;
  username: string;
  isPlatformSuperAdmin: boolean;
  adminSessionVerified?: boolean;
}

/**
 * 운영자 관제 센터 서버 컴포넌트 (/admin)
 * 운영 환경에서는 플랫폼 최고 관리자(isPlatformSuperAdmin === true)가 아닌 경우 notFound()(404)로 은닉함.
 */
export default async function AdminPage() {
  const apiBase = (
    process.env.INTERNAL_API_URL ||
    process.env.NEXT_PUBLIC_API_URL ||
    "http://localhost:8080"
  ).replace(/\/+$/, "");
  const isProduction = process.env.NODE_ENV === "production";
  const cookieStore = cookies();
  const sessionCookie = cookieStore.get("RU_BEACON_SESSION")?.value;

  let isSuperAdmin = !isProduction;
  let initialAdminVerified = false;

  if (sessionCookie) {
    try {
      const res = await fetch(`${apiBase}/api/v1/auth/me`, {
        headers: {
          Cookie: `RU_BEACON_SESSION=${sessionCookie}`,
        },
        cache: "no-store",
      });

      if (res.ok) {
        const data = (await res.json()) as UserProfileResponse;
        isSuperAdmin = data.isPlatformSuperAdmin === true;
        initialAdminVerified = data.adminSessionVerified === true;
      } else if (isProduction) {
        isSuperAdmin = false;
      }
    } catch {
      if (isProduction) {
        isSuperAdmin = false;
      }
    }
  }

  if (!isSuperAdmin) {
    notFound();
  }

  return <AdminConsoleClient initialAdminVerified={initialAdminVerified} />;
}

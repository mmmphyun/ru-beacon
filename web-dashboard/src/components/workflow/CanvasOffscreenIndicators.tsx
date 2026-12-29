"use client";

import React from "react";
import { useReactFlow, useShallow, useViewportStore } from "@xyflow/react";
import type { StudioEdge, StudioNode } from "@/lib/workflow-graph";
import { ArrowDown, ArrowLeft, ArrowRight, ArrowUp } from "lucide-react";

const DEFAULT_NODE_W = 240;
const DEFAULT_NODE_H = 104;

interface OffscreenBucket {
  count: number;
  target: StudioNode | null;
}

function pickNearest(
  current: StudioNode | null,
  candidate: StudioNode,
  dist: (n: StudioNode) => number
): StudioNode {
  if (!current) return candidate;
  return dist(candidate) < dist(current) ? candidate : current;
}

export function CanvasOffscreenIndicators({ nodes }: { nodes: StudioNode[] }) {
  const { setCenter } = useReactFlow<StudioNode, StudioEdge>();
  const { transform, width, height } = useViewportStore(
    useShallow((s) => ({ transform: s.transform, width: s.width, height: s.height }))
  );

  if (!width || !height || nodes.length === 0) return null;
  const [vx, vy, zoom] = transform;

  const left: OffscreenBucket = { count: 0, target: null };
  const right: OffscreenBucket = { count: 0, target: null };
  const top: OffscreenBucket = { count: 0, target: null };
  const bottom: OffscreenBucket = { count: 0, target: null };

  for (const n of nodes) {
    const nw = n.measured?.width ?? DEFAULT_NODE_W;
    const nh = n.measured?.height ?? DEFAULT_NODE_H;
    const nLeft = n.position.x * zoom + vx;
    const nRight = (n.position.x + nw) * zoom + vx;
    const nTop = n.position.y * zoom + vy;
    const nBottom = (n.position.y + nh) * zoom + vy;

    if (nRight < 0) {
      left.count += 1;
      left.target = pickNearest(left.target, n, (c) => -((c.position.x + (c.measured?.width ?? DEFAULT_NODE_W)) * zoom + vx));
    } else if (nLeft > width) {
      right.count += 1;
      right.target = pickNearest(right.target, n, (c) => c.position.x * zoom + vx - width);
    }
    if (nBottom < 0) {
      top.count += 1;
      top.target = pickNearest(top.target, n, (c) => -((c.position.y + (c.measured?.height ?? DEFAULT_NODE_H)) * zoom + vy));
    } else if (nTop > height) {
      bottom.count += 1;
      bottom.target = pickNearest(bottom.target, n, (c) => c.position.y * zoom + vy - height);
    }
  }

  const jumpTo = (node: StudioNode | null) => {
    if (!node) return;
    const nw = node.measured?.width ?? DEFAULT_NODE_W;
    const nh = node.measured?.height ?? DEFAULT_NODE_H;
    setCenter(node.position.x + nw / 2, node.position.y + nh / 2, { zoom: 0.9, duration: 250 });
  };

  return (
    <div className="pointer-events-none absolute inset-0 z-[4]" aria-hidden={false}>
      {left.count > 0 && (
        <>
          <div aria-hidden="true" className="absolute inset-y-0 left-0 w-10 bg-gradient-to-r from-primary/30 to-transparent" />
          <button
            type="button"
            onClick={() => jumpTo(left.target)}
            aria-label={`왼쪽 화면 밖 블록 ${left.count}개로 이동`}
            className="pointer-events-auto absolute left-2 top-1/2 -translate-y-1/2 inline-flex items-center gap-1 rounded-full border border-primary/50 bg-card/95 px-2.5 py-1 text-[11px] font-medium text-foreground shadow-elevation-2 hover:border-primary hover:bg-primary/10 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <ArrowLeft className="w-3 h-3 text-primary" />
            <span>+{left.count}</span>
          </button>
        </>
      )}
      {right.count > 0 && (
        <>
          <div aria-hidden="true" className="absolute inset-y-0 right-0 w-10 bg-gradient-to-l from-primary/30 to-transparent" />
          <button
            type="button"
            onClick={() => jumpTo(right.target)}
            aria-label={`오른쪽 화면 밖 블록 ${right.count}개로 이동`}
            className="pointer-events-auto absolute right-2 top-1/2 -translate-y-1/2 inline-flex items-center gap-1 rounded-full border border-primary/50 bg-card/95 px-2.5 py-1 text-[11px] font-medium text-foreground shadow-elevation-2 hover:border-primary hover:bg-primary/10 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <span>+{right.count}</span>
            <ArrowRight className="w-3 h-3 text-primary" />
          </button>
        </>
      )}
      {top.count > 0 && (
        <>
          <div aria-hidden="true" className="absolute inset-x-0 top-0 h-8 bg-gradient-to-b from-primary/30 to-transparent" />
          <button
            type="button"
            onClick={() => jumpTo(top.target)}
            aria-label={`위쪽 화면 밖 블록 ${top.count}개로 이동`}
            className="pointer-events-auto absolute top-2 left-1/2 -translate-x-1/2 inline-flex items-center gap-1 rounded-full border border-primary/50 bg-card/95 px-2.5 py-1 text-[11px] font-medium text-foreground shadow-elevation-2 hover:border-primary hover:bg-primary/10 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <ArrowUp className="w-3 h-3 text-primary" />
            <span>+{top.count}</span>
          </button>
        </>
      )}
      {bottom.count > 0 && (
        <>
          <div aria-hidden="true" className="absolute inset-x-0 bottom-0 h-8 bg-gradient-to-t from-primary/30 to-transparent" />
          <button
            type="button"
            onClick={() => jumpTo(bottom.target)}
            aria-label={`아래쪽 화면 밖 블록 ${bottom.count}개로 이동`}
            className="pointer-events-auto absolute bottom-2 left-1/2 -translate-x-1/2 inline-flex items-center gap-1 rounded-full border border-primary/50 bg-card/95 px-2.5 py-1 text-[11px] font-medium text-foreground shadow-elevation-2 hover:border-primary hover:bg-primary/10 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          >
            <ArrowDown className="w-3 h-3 text-primary" />
            <span>+{bottom.count}</span>
          </button>
        </>
      )}
    </div>
  );
}

import { type CSSProperties, useId } from 'react';

interface BrandMarkProps {
  /**
   * Visual width & height in CSS pixels (1:1 square topological "S"-graph emblem).
   * Renders the exact same crisp vector SVG at every scale — from 16px tabs and
   * 28px navbar headers up to 76px+ Sign-In Gate hero displays.
   */
  size?: number;
  variant?: 'auto' | 'icon' | 'hero';
  style?: CSSProperties;
}

export function BrandMark({ size = 28, style }: BrandMarkProps) {
  const gradId = useId();
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 64 64"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
      style={{
        display: 'block',
        flexShrink: 0,
        ...style,
      }}
    >
      <defs>
        <linearGradient id={gradId} x1="12" y1="10" x2="52" y2="54" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#38BDF8" />
          <stop offset="52%" stopColor="#6366F1" />
          <stop offset="100%" stopColor="#4338CA" />
        </linearGradient>
      </defs>
      {/* Secondary cross-table relational lattice links (180-deg exact symmetry, anchored inside nodes) */}
      <path
        d="M17.5 19.5 V39 M46.5 25 V44.5"
        stroke="#6366F1"
        strokeOpacity="0.28"
        strokeWidth="3.2"
        strokeLinecap="round"
      />
      {/* Primary directed topological DAG wave path tracing "S" */}
      <path
        d="M48 14 H22 C16 14 14 19.5 18 23.5 L46 40.5 C50 44.5 48 50 42 50 H16"
        stroke={`url(#${gradId})`}
        strokeWidth="6.2"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      {/* Wave 0: Root Seed Node (top-right) */}
      <circle cx="48" cy="14" r="6.8" fill="#38BDF8" />
      <circle cx="48" cy="14" r="2.6" fill="#0F172A" />
      {/* Wave 1: Parent/Child Node (top-left) */}
      <circle cx="17.5" cy="18.5" r="5.6" fill="#6366F1" />
      <circle cx="17.5" cy="18.5" r="2" fill="#E0F2FE" />
      {/* Wave 2: Child/Join Node (bottom-right) */}
      <circle cx="46.5" cy="45.5" r="5.6" fill="#4F46E5" />
      <circle cx="46.5" cy="45.5" r="2" fill="#E0F2FE" />
      {/* Wave 3: Terminal Leaf / Rollup Node (bottom-left) */}
      <circle cx="16" cy="50" r="6.8" fill="#4338CA" />
      <circle cx="16" cy="50" r="2.6" fill="#E0F2FE" />
    </svg>
  );
}

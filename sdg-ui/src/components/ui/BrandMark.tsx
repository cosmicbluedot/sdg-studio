import type { CSSProperties } from 'react';

interface BrandMarkProps {
  size?: number;
  style?: CSSProperties;
}

/**
 * Custom geometric SDG Studio logomark: interlocking relational planes inside a sculpted indigo tile.
 */
export function BrandMark({ size = 28, style }: BrandMarkProps) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 32 32"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
      style={{ display: 'block', flexShrink: 0, ...style }}
    >
      <defs>
        <linearGradient id="sdg-mark-bg" x1="2" y1="1" x2="30" y2="31" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#6366F1" />
          <stop offset="100%" stopColor="#4338CA" />
        </linearGradient>
        <linearGradient id="sdg-mark-sheen" x1="16" y1="0" x2="16" y2="18" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#FFFFFF" stopOpacity="0.26" />
          <stop offset="100%" stopColor="#FFFFFF" stopOpacity="0" />
        </linearGradient>
      </defs>
      <rect width="32" height="32" rx="8" fill="url(#sdg-mark-bg)" />
      <rect x="0.75" y="0.75" width="30.5" height="30.5" rx="7.25" stroke="#FFFFFF" strokeOpacity="0.18" strokeWidth="1.5" />
      <rect width="32" height="16" rx="8" fill="url(#sdg-mark-sheen)" />
      {/* Sculpted relational diamond + cascading child planes */}
      <path
        d="M16 7.5L24.5 12.2L16 16.9L7.5 12.2L16 7.5Z"
        fill="#FFFFFF"
        fillOpacity="0.96"
      />
      <path
        d="M8.5 16.5L16 20.65L23.5 16.5"
        stroke="#FFFFFF"
        strokeOpacity="0.82"
        strokeWidth="2.1"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <path
        d="M10.5 20.8L16 23.85L21.5 20.8"
        stroke="#C7D2FE"
        strokeWidth="2.1"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

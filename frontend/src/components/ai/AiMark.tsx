import React from 'react';
import { Wand2 } from 'lucide-react';
import { cn } from '../../utils';

/**
 * The one mark on everything in Aperture that AI decides, suggests or writes: a magic wand on a
 * magenta-to-amber gradient, a hue the slate-and-cyan palette uses nowhere else, so it reads as
 * "AI" at a glance and never as a status colour.
 *
 * Deliberately one mark saying only "AI": no model names and no kinds (user decision, 2026-12-17).
 */
interface AiMarkProps {
  /** Wand only, for tight spots (stepper stages, avatars, the Copilot launcher). */
  iconOnly?: boolean;
  size?: 'sm' | 'md';
  className?: string;
}

export const AiMark: React.FC<AiMarkProps> = ({ iconOnly, size = 'sm', className }) => {
  const md = size === 'md';

  return (
    // A native title, not the shared Tooltip: that renders a <div>, and this mark sits inside
    // headings, paragraphs and buttons, where a <div> is invalid.
    <span
      role="img"
      title="AI"
      aria-label="AI"
      className={cn(
        'group/ai inline-flex items-center justify-center shrink-0 select-none',
        'bg-gradient-to-br from-[#d6246e] via-[#e8504a] to-[#f39a1f] text-white',
        'shadow-[0_1px_6px_-1px_rgba(214,36,110,0.55)] ring-1 ring-white/25',
        iconOnly
          ? cn('rounded-full', md ? 'w-7 h-7' : 'w-5 h-5')
          : cn('rounded-full gap-1 font-semibold tracking-wide',
              md ? 'h-6 pl-1.5 pr-2.5 text-[11px]' : 'h-[18px] pl-1 pr-2 text-[10px]'),
        className,
      )}
    >
      <Wand2
        aria-hidden
        strokeWidth={2.5}
        className={cn(
          md ? 'w-3.5 h-3.5' : 'w-3 h-3',
          'motion-safe:transition-transform motion-safe:duration-300 motion-safe:group-hover/ai:-rotate-12 motion-safe:group-hover/ai:scale-110',
        )}
      />
      {!iconOnly && <span className="leading-none">AI</span>}
    </span>
  );
};

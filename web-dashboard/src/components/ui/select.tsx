import * as React from "react";
import { ChevronDown } from "lucide-react";

export interface SelectProps extends React.SelectHTMLAttributes<HTMLSelectElement> {
  selectSize?: "sm" | "md";
  containerClassName?: string;
}

const SIZE_CLASSES = {
  sm: "h-7 pl-2.5 pr-7 text-xs",
  md: "h-9 pl-3 pr-8 text-xs w-full",
} as const;

export const Select = React.forwardRef<HTMLSelectElement, SelectProps>(
  ({ className = "", containerClassName = "", selectSize = "md", style, ...props }, ref) => {
    const widthClass = selectSize === "md" ? "w-full" : "";
    return (
      <div className={`relative inline-flex items-center ${widthClass} ${containerClassName}`}>
        <select
          ref={ref}
          style={{ appearance: "none", WebkitAppearance: "none", MozAppearance: "none", ...style }}
          className={`rb-select appearance-none rounded border border-input bg-background py-0 leading-normal text-foreground transition-colors hover:border-muted-foreground/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50 ${SIZE_CLASSES[selectSize]} ${className}`}
          {...props}
        />
        <ChevronDown
          aria-hidden="true"
          className="pointer-events-none absolute right-2 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-muted-foreground"
        />
      </div>
    );
  }
);
Select.displayName = "Select";

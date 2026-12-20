/**
 * HuliCode 插件页面组件库（`/__hulicode/hulicode-ui-vue.js`）的模板类型声明。
 *
 * 组件库在运行时挂到全局 `window.HuliCodeUI`，页面通过 `app.use(HuliCodeUI)` 注册。
 * 本文件由 `@jieapi/plugin-sdk/page/vue` 导出，把同名组件并入 Vue 的 `GlobalComponents`，
 * 让 Volar / vue-tsc 在模板里补全 `<HuliCodeButton>`、`<hulicode-button>` 等标签与它们的 props。
 *
 * 需要项目安装 `vue`（仅用于类型，构建时仍使用 `/__hulicode/vue.global.prod.js`）。
 */

import type {
  ComponentOptionsMixin,
  ComputedOptions,
  DefineComponent,
  EmitsOptions,
  MethodOptions,
} from 'vue';

export type { PermissionRequest, PermissionDecision, PluginObservationPayloads } from './host';

type HuliCodeOption = { label: string; value: string };

type HuliCodeComponent<Props, Emits extends EmitsOptions> = DefineComponent<
  Props,
  {},
  {},
  ComputedOptions,
  MethodOptions,
  ComponentOptionsMixin,
  ComponentOptionsMixin,
  Emits
>;

interface HuliCodeBadgeProps {
  text?: string;
  kind?: string;
}

interface HuliCodeGroupProps {
  title?: string;
  collapsible?: boolean;
  /** 支持 `v-model:expanded`。 */
  expanded?: boolean;
}

interface HuliCodeRowProps {
  title?: string;
  subtitle?: string;
  badge?: string;
  badgeKind?: string;
  /** `HuliCodeUI.icons` 中的图标名。 */
  icon?: string;
  chevron?: boolean;
  selectable?: boolean;
  selected?: boolean;
}

interface HuliCodeFieldProps {
  label?: string;
}

interface HuliCodeSegmentedProps {
  modelValue?: string;
  options?: HuliCodeOption[];
  disabled?: boolean;
}

interface HuliCodeButtonProps {
  /** 同 `hulicode-button-{variant}` 的样式变体。 */
  variant?: string;
  compact?: boolean;
  disabled?: boolean;
}

interface HuliCodeEmptyProps {
  text?: string;
}

interface HuliCodeMarkdownProps {
  text?: string;
}

interface HuliCodeIconButtonProps {
  /** 无障碍标签，同时用于 title。 */
  label?: string;
}

interface HuliCodeSwipeRowProps {
  disabled?: boolean;
  actionText?: string;
}

interface HuliCodeSwitchProps {
  modelValue?: boolean;
  disabled?: boolean;
}

interface HuliCodeInputProps {
  modelValue?: string;
  placeholder?: string;
  disabled?: boolean;
  type?: string;
}

interface HuliCodeTextareaProps {
  modelValue?: string;
  placeholder?: string;
  disabled?: boolean;
}

interface HuliCodeSelectProps {
  modelValue?: string;
  options?: HuliCodeOption[];
  disabled?: boolean;
}

interface HuliCodeDividerProps {
  flat?: boolean;
}

interface HuliCodeInfoRowProps {
  label?: string;
  value?: string;
}

interface HuliCodeBottomSheetProps {
  modelValue?: boolean;
  title?: string;
}

interface HuliCodeDialogProps {
  modelValue?: boolean;
  title?: string;
  message?: string;
  confirmText?: string;
  cancelText?: string;
  confirmDisabled?: boolean;
}

declare module 'vue' {
  export interface GlobalComponents {
    HuliCodeBadge: DefineComponent<HuliCodeBadgeProps>;
    HuliCodeCard: DefineComponent;
    HuliCodeGroup: HuliCodeComponent<HuliCodeGroupProps, {
      'update:expanded': (expanded: boolean) => void;
    }>;
    HuliCodeRow: HuliCodeComponent<HuliCodeRowProps, {
      click: (event: MouseEvent) => void;
    }>;
    HuliCodeField: DefineComponent<HuliCodeFieldProps>;
    HuliCodeSegmented: HuliCodeComponent<HuliCodeSegmentedProps, {
      'update:modelValue': (value: string) => void;
    }>;
    HuliCodeButton: HuliCodeComponent<HuliCodeButtonProps, {
      click: (event: MouseEvent) => void;
    }>;
    HuliCodeEmpty: DefineComponent<HuliCodeEmptyProps>;
    HuliCodeMarkdown: DefineComponent<HuliCodeMarkdownProps>;
    HuliCodeIconButton: HuliCodeComponent<HuliCodeIconButtonProps, {
      click: (event: MouseEvent) => void;
    }>;
    HuliCodeSwipeRow: HuliCodeComponent<HuliCodeSwipeRowProps, {
      delete: () => void;
    }>;
    HuliCodeSwitch: HuliCodeComponent<HuliCodeSwitchProps, {
      'update:modelValue': (value: boolean) => void;
    }>;
    HuliCodeInput: HuliCodeComponent<HuliCodeInputProps, {
      'update:modelValue': (value: string) => void;
    }>;
    HuliCodeTextarea: HuliCodeComponent<HuliCodeTextareaProps, {
      'update:modelValue': (value: string) => void;
    }>;
    HuliCodeSelect: HuliCodeComponent<HuliCodeSelectProps, {
      'update:modelValue': (value: string) => void;
    }>;
    HuliCodeDivider: DefineComponent<HuliCodeDividerProps>;
    HuliCodeInfoRow: DefineComponent<HuliCodeInfoRowProps>;
    HuliCodeBottomSheet: HuliCodeComponent<HuliCodeBottomSheetProps, {
      'update:modelValue': (value: boolean) => void;
    }>;
    HuliCodeDialog: HuliCodeComponent<HuliCodeDialogProps, {
      'update:modelValue': (value: boolean) => void;
      confirm: () => void;
      cancel: () => void;
    }>;
  }
}

export {};

/// <reference types="vite/client" />
/// <reference types="element-plus/global" />

import type { IpcApi } from '@shared/types';

declare global {
  interface Window {
    api: IpcApi;
  }
}

export {};

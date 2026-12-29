import { vi } from "vitest";

export const toastMock = {
  success: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
  info: vi.fn(),
  loading: vi.fn(),
  dismiss: vi.fn(),
  clear: vi.fn(),
  update: vi.fn(),
  promise: vi.fn(),
};

export function resetToastMock() {
  toastMock.success.mockReset();
  toastMock.error.mockReset();
  toastMock.warning.mockReset();
  toastMock.info.mockReset();
}

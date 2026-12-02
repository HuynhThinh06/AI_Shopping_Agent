import { apiClient } from './client';

export interface LoginRequest {
  usernameOrEmail: string;
  password: string;
}

export interface RegisterRequest {
  username: string;
  email: string;
  password: string;
  displayName?: string;
}

export interface UserSummary {
  id: number;
  username: string;
  email: string;
  displayName: string;
  role: string;
  isActive: boolean;
}

export interface AuthResponse {
  token: string;
  accessToken?: string;
  expiresIn?: number;
  tokenType: string;
  user: UserSummary;
}

export interface UserSessionDTO {
  id: number;
  deviceInfo: string;
  ipAddress: string;
  createdAt: string;
  lastActiveAt: string;
  isCurrent: boolean;
}

export interface RegisterInitiateResponse {
  message: string;
  email: string;
  expiresInSeconds: number;
  cooldownSeconds: number;
}

export interface VerifyOtpRequest {
  email: string;
  otp: string;
}

export interface ResendOtpRequest {
  email: string;
}

export interface ChangePasswordRequest {
  currentPassword: string;
  newPassword: string;
}

export interface ForgotPasswordRequest {
  email: string;
}

export interface ResetPasswordRequest {
  email: string;
  otp: string;
  newPassword: string;
}

export const authApi = {
  login: async (data: LoginRequest): Promise<AuthResponse> => {
    const res = await apiClient.post<AuthResponse>('/auth/login', data);
    return res.data;
  },

  registerInitiate: async (data: RegisterRequest): Promise<RegisterInitiateResponse> => {
    const res = await apiClient.post<RegisterInitiateResponse>('/auth/register-initiate', data);
    return res.data;
  },

  verifyRegistrationOtp: async (data: VerifyOtpRequest): Promise<AuthResponse> => {
    const res = await apiClient.post<AuthResponse>('/auth/register-verify', data);
    return res.data;
  },

  resendOtp: async (data: ResendOtpRequest): Promise<RegisterInitiateResponse> => {
    const res = await apiClient.post<RegisterInitiateResponse>('/auth/resend-otp', data);
    return res.data;
  },

  refreshToken: async (): Promise<AuthResponse> => {
    const res = await apiClient.post<AuthResponse>('/auth/refresh', {});
    return res.data;
  },

  logout: async (): Promise<void> => {
    try {
      await apiClient.post('/auth/logout', {});
    } catch {
      // Ignored: cleanup client-side regardless
    }
  },

  changePassword: async (data: ChangePasswordRequest): Promise<{ success: boolean; message: string }> => {
    const res = await apiClient.post<{ success: boolean; message: string }>('/auth/change-password', data);
    return res.data;
  },

  forgotPassword: async (data: ForgotPasswordRequest): Promise<RegisterInitiateResponse> => {
    const res = await apiClient.post<RegisterInitiateResponse>('/auth/forgot-password', data);
    return res.data;
  },

  resetPassword: async (data: ResetPasswordRequest): Promise<{ success: boolean; message: string }> => {
    const res = await apiClient.post<{ success: boolean; message: string }>('/auth/reset-password', data);
    return res.data;
  },

  getMe: async (): Promise<UserSummary> => {
    const res = await apiClient.get<UserSummary>('/auth/me');
    return res.data;
  },

  updateProfile: async (data: { displayName: string }): Promise<UserSummary> => {
    const res = await apiClient.put<UserSummary>('/auth/me', data);
    return res.data;
  },

  getSessions: async (): Promise<UserSessionDTO[]> => {
    const res = await apiClient.get<UserSessionDTO[]>('/auth/sessions');
    return res.data;
  },

  revokeSession: async (sessionId: number): Promise<void> => {
    await apiClient.delete(`/auth/sessions/${sessionId}`);
  },

  revokeOtherSessions: async (): Promise<void> => {
    await apiClient.delete('/auth/sessions/other');
  },
};

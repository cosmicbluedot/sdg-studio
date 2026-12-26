import type { ApplyPackRequest, ApplyPackResponse, PackCatalogResponse } from '../types';
import { buildApiPath, request } from './http';

export const packsApi = {
  listPacks: () => request<PackCatalogResponse>(buildApiPath('/api/v1/packs')),

  applyPack: (project: string, payload: ApplyPackRequest) =>
    request<ApplyPackResponse>(buildApiPath('/api/v1/projects/{project}/packs/apply', { project }), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),
};

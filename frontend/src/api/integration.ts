import { api } from './axios';
import { DiscoveredResource, ProviderResourceMapping, CreateMappingPayload } from '../types/integration';

const API_BASE_URL = '/providers';
const MAPPINGS_API_URL = '/integration/mappings';

export const integrationApi = {
  discoverResources: async (providerConnectionId: string, resourceType: string): Promise<DiscoveredResource[]> => {
    const response = await api.get(`${API_BASE_URL}/${providerConnectionId}/discover/${resourceType}`);
    return response.data;
  },

  createMapping: async (payload: CreateMappingPayload): Promise<ProviderResourceMapping> => {
    const response = await api.post(MAPPINGS_API_URL, payload);
    return response.data;
  },

  getMappingsForResource: async (resourceType: string, internalResourceId: string): Promise<ProviderResourceMapping[]> => {
    const response = await api.get(`${MAPPINGS_API_URL}/resource/${resourceType}/${internalResourceId}`);
    return response.data;
  },
  
  deleteMapping: async (mappingId: string): Promise<void> => {
    await api.delete(`${MAPPINGS_API_URL}/${mappingId}`);
  }
};

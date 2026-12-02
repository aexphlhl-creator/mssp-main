export const ENABLE_DEVICE_UI_MOCK = false; // real provider data only; flip locally for UI work

export const mockDeviceData = {
  id: 'mock-device-001',
  hostname: 'WIN-MSP-001',
  status: 'ONLINE',
  siteName: 'Hanoi Head Office',
  deviceType: 'PC',
  operatingSystem: 'Windows 11 Pro',
  ipAddress: '192.168.10.25',
  publicIp: '203.0.113.25',
  lastSeenAt: new Date().toISOString(),
  cpuUsage: 32,
  memoryUsage: 61,
  diskUsage: 74,
  alertCount: 4,
  providerMappings: [
    {
      providerConnectionId: 'mock-conn-01',
      providerName: 'Zabbix',
      providerDisplayName: 'Zabbix',
      externalResourceId: 'zabbix-host-001',
      syncStatus: 'OK'
    }
  ]
};

export const mockDeviceTickets = [
  {
    id: 'mock-ticket-1',
    ticketNumber: 'INC-1024',
    title: 'Windows workstation performance issue',
    priority: 'HIGH',
    status: 'OPEN'
  },
  {
    id: 'mock-ticket-2',
    ticketNumber: 'REQ-1041',
    title: 'Install security software',
    priority: 'MEDIUM',
    status: 'IN PROGRESS'
  }
];

import { createRouter, createWebHistory } from 'vue-router'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', component: () => import('../features/overview/OverviewView.vue') },
    { path: '/flights', component: () => import('../features/flight/FlightView.vue') },
    { path: '/policies', component: () => import('../features/policy/PolicyView.vue') },
    { path: '/claims', component: () => import('../features/claim/ClaimView.vue') },
    { path: '/finance', component: () => import('../features/finance/FinanceView.vue') },
    { path: '/analytics', component: () => import('../features/analytics/AnalyticsView.vue') },
  ],
})

export default router

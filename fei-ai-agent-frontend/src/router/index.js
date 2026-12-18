import { createRouter, createWebHistory } from 'vue-router'
import HomeView from '../views/HomeView.vue'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      name: 'home',
      component: HomeView,
      meta: { title: '平台概览' },
    },
    {
      path: '/agent',
      alias: '/manus',
      name: 'agent',
      component: () => import('../views/ManusView.vue'),
      meta: { title: '智能任务工作台' },
    },
    {
      path: '/knowledge',
      name: 'knowledge',
      component: () => import('../views/KnowledgeBaseView.vue'),
      meta: { title: '企业知识库与混合检索' },
    },
  ],
})

router.afterEach((to) => {
  document.title = to.meta.title ? `${to.meta.title} · Fei AI Agent` : 'Fei AI Agent'
})

export default router

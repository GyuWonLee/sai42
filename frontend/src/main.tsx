import { DEMO_MODE, setDefaultFetcher } from './shared/api/httpClient'
import { demoFetch } from './features/preparation/api/demoPreparationServer'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './app/styles/global.css'
import './shared/lib/focusMode'
import './shared/lib/formValidation'
import App from './app/App'

// 11-11: 시연(dev:demo)은 화면을 따로 두지 않고 데이터 통로만 가짜 서버로
if (DEMO_MODE) setDefaultFetcher(demoFetch)

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)

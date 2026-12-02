// Official issuer identities. Download provenance is in assets/agencies/sources.json.
import seongnam from '../../assets/agencies/seongnam.svg'
import moleg from '../../assets/agencies/moleg.png'
import ssis from '../../assets/agencies/ssis.svg'
import gyeonggi from '../../assets/agencies/gyeonggi.png'
import nia from '../../assets/agencies/nia.png'
import nhis from '../../assets/agencies/nhis.png'
import daejeon from '../../assets/agencies/daejeon.png'
import keris from '../../assets/agencies/keris.png'
import mois from '../../assets/agencies/mois.png'
import bpa from '../../assets/agencies/bpa.svg'
import pps from '../../assets/agencies/pps.png'
import kcisa from '../../assets/agencies/kcisa.png'
import dapa from '../../assets/agencies/dapa.svg'
import gwto from '../../assets/agencies/gwto.png'
import seoul from '../../assets/agencies/seoul.png'
import busan from '../../assets/agencies/busan.png'
import molit from '../../assets/agencies/molit.png'

export const AGENCY_LOGOS: Record<string, string> = {
  '성남시': seongnam,
  '법제처': moleg,
  '한국사회보장정보원': ssis,
  '경기도': gyeonggi,
  '한국지능정보사회진흥원': nia,
  '국민건강보험공단': nhis,
  '대전광역시': daejeon,
  '한국교육학술정보원': keris,
  '행정안전부': mois,
  '부산항만공사': bpa,
  '조달청': pps,
  '한국문화정보원': kcisa,
  '방위사업청': dapa,
  '강원관광재단': gwto,
  '서울특별시': seoul,
  '부산광역시': busan,
  '국토교통부': molit,
}

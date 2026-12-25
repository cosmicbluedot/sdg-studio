export interface FakerPresetOption {
  value: string;
  label: string;
}

export interface FakerPresetGroup {
  group: string;
  items: FakerPresetOption[];
}

export const FAKER_PRESET_GROUPS: FakerPresetGroup[] = [
  {
    group: 'People & Identity',
    items: [
      { value: 'name.firstName', label: 'First Name · name.firstName' },
      { value: 'name.lastName', label: 'Last Name · name.lastName' },
      { value: 'name.fullName', label: 'Full Name · name.fullName' },
      { value: 'name.prefix', label: 'Name Prefix · name.prefix' },
      { value: 'name.suffix', label: 'Name Suffix · name.suffix' },
      { value: 'name.title', label: 'Professional Title · name.title' },
      { value: 'name.username', label: 'Username · name.username' },
      { value: 'job.title', label: 'Job Title · job.title' },
      { value: 'job.field', label: 'Job Field · job.field' },
      { value: 'job.seniority', label: 'Job Seniority · job.seniority' },
      { value: 'job.position', label: 'Job Position · job.position' },
    ],
  },
  {
    group: 'Contact & Internet',
    items: [
      { value: 'internet.emailAddress', label: 'Email Address · internet.emailAddress' },
      { value: 'internet.safeEmailAddress', label: 'Safe Email (example.org) · internet.safeEmailAddress' },
      { value: 'internet.domainName', label: 'Domain Name · internet.domainName' },
      { value: 'internet.url', label: 'Website URL · internet.url' },
      { value: 'internet.ipV4Address', label: 'IPv4 Address · internet.ipV4Address' },
      { value: 'internet.ipV6Address', label: 'IPv6 Address · internet.ipV6Address' },
      { value: 'internet.macAddress', label: 'MAC Address · internet.macAddress' },
      { value: 'internet.userAgent', label: 'Browser User-Agent · internet.userAgent' },
      { value: 'internet.slug', label: 'URL Slug · internet.slug' },
      { value: 'phone.phoneNumber', label: 'Phone Number · phone.phoneNumber' },
      { value: 'phone.cellPhone', label: 'Mobile Phone · phone.cellPhone' },
    ],
  },
  {
    group: 'Address & Geography',
    items: [
      { value: 'address.streetAddress', label: 'Street Address · address.streetAddress' },
      { value: 'address.secondaryAddress', label: 'Apt / Suite · address.secondaryAddress' },
      { value: 'address.city', label: 'City · address.city' },
      { value: 'address.state', label: 'State (Full) · address.state' },
      { value: 'address.stateAbbr', label: 'State Code · address.stateAbbr' },
      { value: 'address.zipCode', label: 'Postal / ZIP Code · address.zipCode' },
      { value: 'address.country', label: 'Country · address.country' },
      { value: 'address.countryCode', label: 'Country Code · address.countryCode' },
      { value: 'address.latitude', label: 'Latitude · address.latitude' },
      { value: 'address.longitude', label: 'Longitude · address.longitude' },
      { value: 'address.timeZone', label: 'IANA Time Zone · address.timeZone' },
      { value: 'address.fullAddress', label: 'Full Address · address.fullAddress' },
    ],
  },
  {
    group: 'Company & Commerce',
    items: [
      { value: 'company.name', label: 'Company Name · company.name' },
      { value: 'company.industry', label: 'Industry · company.industry' },
      { value: 'company.profession', label: 'Profession · company.profession' },
      { value: 'company.bs', label: 'Company Tagline · company.bs' },
      { value: 'company.buzzword', label: 'Buzzword · company.buzzword' },
      { value: 'company.url', label: 'Company URL · company.url' },
      { value: 'commerce.productName', label: 'Product Name · commerce.productName' },
      { value: 'commerce.department', label: 'Department · commerce.department' },
      { value: 'commerce.material', label: 'Material · commerce.material' },
      { value: 'commerce.brand', label: 'Brand · commerce.brand' },
      { value: 'commerce.price', label: 'Price String · commerce.price' },
      { value: 'commerce.promotionCode', label: 'Promo Code · commerce.promotionCode' },
      { value: 'barcode.ean13', label: 'EAN-13 Barcode · barcode.ean13' },
      { value: 'barcode.ean8', label: 'EAN-8 Barcode · barcode.ean8' },
    ],
  },
  {
    group: 'Finance & Banking',
    items: [
      { value: 'finance.validIban', label: 'ISO-13616 Valid IBAN · finance.validIban' },
      { value: 'finance.iban', label: 'IBAN · finance.iban' },
      { value: 'finance.bic', label: 'SWIFT / BIC · finance.bic' },
      { value: 'finance.luhnCard', label: 'Luhn-Valid Test Card · finance.luhnCard' },
      { value: 'finance.creditCard', label: 'Credit Card Number · finance.creditCard' },
      { value: 'finance.routingNumber', label: 'ABA Routing Number · finance.routingNumber' },
      { value: 'finance.cusip', label: 'CUSIP Security ID · finance.cusip' },
      { value: 'finance.isin', label: 'ISIN Security ID · finance.isin' },
      { value: 'currency.code', label: 'ISO Currency Code · currency.code' },
      { value: 'currency.name', label: 'Currency Name · currency.name' },
      { value: 'stock.nsdqSymbol', label: 'NASDAQ Ticker · stock.nsdqSymbol' },
      { value: 'stock.nyseSymbol', label: 'NYSE Ticker · stock.nyseSymbol' },
    ],
  },
  {
    group: 'Healthcare & Life Sciences',
    items: [
      { value: 'healthcare.npi', label: 'CMS Valid NPI · healthcare.npi' },
      { value: 'medical.diseaseName', label: 'Condition / Disease · medical.diseaseName' },
      { value: 'medical.medicineName', label: 'Medication · medical.medicineName' },
      { value: 'medical.hospitalName', label: 'Hospital Name · medical.hospitalName' },
      { value: 'medical.symptoms', label: 'Symptom · medical.symptoms' },
    ],
  },
  {
    group: 'Government, Regulatory & Vehicles',
    items: [
      { value: 'id.validSsn', label: 'SSA-Valid Synthetic SSN · id.validSsn' },
      { value: 'id.testSsn', label: '900-Series Test SSN · id.testSsn' },
      { value: 'id.testEin', label: 'Test EIN (99-xxxxxxx) · id.testEin' },
      { value: 'idNumber.valid', label: 'National ID · idNumber.valid' },
      { value: 'passport.valid', label: 'Passport Number · passport.valid' },
      { value: 'auto.vin', label: 'ISO-3779 Valid VIN · auto.vin' },
      { value: 'vehicle.make', label: 'Vehicle Make · vehicle.make' },
      { value: 'vehicle.model', label: 'Vehicle Model · vehicle.model' },
      { value: 'vehicle.licensePlate', label: 'License Plate · vehicle.licensePlate' },
    ],
  },
  {
    group: 'Tech, Cloud & DevOps',
    items: [
      { value: 'app.name', label: 'App Name · app.name' },
      { value: 'app.version', label: 'SemVer Version · app.version' },
      { value: 'aws.region', label: 'AWS Region · aws.region' },
      { value: 'aws.service', label: 'AWS Service · aws.service' },
      { value: 'device.modelName', label: 'Device Model · device.modelName' },
      { value: 'device.platform', label: 'OS / Platform · device.platform' },
      { value: 'device.manufacturer', label: 'Hardware Vendor · device.manufacturer' },
      { value: 'crypto.sha256', label: 'SHA-256 Digest · crypto.sha256' },
      { value: 'crypto.md5', label: 'MD5 Digest · crypto.md5' },
      { value: 'file.fileName', label: 'File Name · file.fileName' },
      { value: 'file.mimeType', label: 'MIME Type · file.mimeType' },
      { value: 'programmingLanguage.name', label: 'Programming Language · programmingLanguage.name' },
    ],
  },
  {
    group: 'Text, Books & Colors',
    items: [
      { value: 'lorem.word', label: 'Single Word · lorem.word' },
      { value: 'lorem.words', label: 'Short Phrase (3 words) · lorem.words' },
      { value: 'lorem.sentence', label: 'Sentence · lorem.sentence' },
      { value: 'lorem.paragraph', label: 'Paragraph · lorem.paragraph' },
      { value: 'book.title', label: 'Book Title · book.title' },
      { value: 'color.name', label: 'Color Name · color.name' },
      { value: 'color.hex', label: 'Hex Color · color.hex' },
    ],
  },
  {
    group: 'Logistics & Aviation',
    items: [
      { value: 'aviation.airport', label: 'ICAO Airport Code · aviation.airport' },
      { value: 'aviation.airline', label: 'Airline · aviation.airline' },
      { value: 'aviation.flight', label: 'Flight Number · aviation.flight' },
      { value: 'nation.isoCountry', label: 'ISO Country Code · nation.isoCountry' },
      { value: 'nation.isoLanguage', label: 'ISO Language Code · nation.isoLanguage' },
    ],
  },
];

const KNOWN_VALUES = new Set(FAKER_PRESET_GROUPS.flatMap((g) => g.items.map((i) => i.value)));

/** Includes any custom Datafaker expression present in YAML so it always renders cleanly in Select. */
export function buildFakerSelectData(currentValue?: string | null): FakerPresetGroup[] {
  const trimmed = currentValue?.trim();
  if (!trimmed || KNOWN_VALUES.has(trimmed)) return FAKER_PRESET_GROUPS;
  return [{ group: 'Custom Expression', items: [{ value: trimmed, label: trimmed }] }, ...FAKER_PRESET_GROUPS];
}

import { config } from '../../config.js';
import { S3StagingProvider } from './S3StagingProvider.js';

export class FilebaseStorageProvider extends S3StagingProvider {
  constructor(override = null) {
    super('filebase', override || config.filebase);
  }
}
